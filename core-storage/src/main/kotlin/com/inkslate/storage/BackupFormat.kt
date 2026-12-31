package com.inkslate.storage

import com.inkslate.canvas.*
import java.io.*
import java.security.MessageDigest
import java.util.zip.*
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

enum class BackupType { FULL_LIBRARY, SINGLE_DOCUMENT }

@Serializable
internal data class BackupManifest(
    val version: Int, val type: BackupType, val timestamp: Long,
    val folders: List<FolderEntity>, val documents: List<DocumentEntity>, val pages: List<PageEntity>,
    val tags: List<TagEntity>, val document_tags: List<DocumentTagCrossRef>,
    val excerpt_links: List<ExcerptLinkEntity>, val sha256: Map<String,String>,
    val externalSources: Map<String,String>
) {
    fun validate() {
        require(version == 1 && timestamp >= 0)
        if (type == BackupType.SINGLE_DOCUMENT) require(documents.size == 1)
        else require(externalSources.isEmpty())
        fun ids(list: List<String>): Set<String> {
            require(list.all { it.matches(validId) } && list.distinctBy { it.lowercase() }.size == list.size)
            return list.toSet()
        }
        val dirs = ids(folders.map { it.id })
        val docs = ids(documents.map { it.id })
        val labels = ids(tags.map { it.id })
        ids(pages.map { it.id })
        ids(excerpt_links.map { it.excerptId })
        require(excerpt_links.all { it.note == it.note.excerptNotePrefix() }) { "摘录备注超过 500 字" }
        require((dirs intersect docs).isEmpty())
        val byId = folders.associateBy { it.id }
        fun validParent(id: String?,trash: Long?) {
            require(trash == null || trash >= 0)
            if (id != null) require(id in dirs && (trash != null || byId.getValue(id).trashedAt == null))
        }
        val processed = mutableSetOf<String>()
        for (row in folders) {
            require(row.title.isNotBlank())
            validParent(row.parentId,row.trashedAt)
            var next: String? = row.id
            val chain = mutableSetOf<String>()
            while (next != null && next !in processed) {
                require(chain.add(next))
                next = byId.getValue(next).parentId
            }
            processed.addAll(chain)
        }
        require(tags.all { it.title.isNotBlank() } && tags.distinctBy { it.title }.size == tags.size)
        require(document_tags.distinct().size == document_tags.size &&
            document_tags.all { it.documentId in docs && it.tagId in labels })
        val grouped = pages.groupBy { it.documentId }
        require(grouped.keys == docs)
        for (doc in documents) {
            validParent(doc.folderId,doc.trashedAt)
            require(doc.createdAt >= 0 && doc.updatedAt >= 0 && (doc.updatedAt == 0L || doc.updatedAt >= doc.createdAt))
            require(doc.title.isNotBlank() && doc.type in setOf("NOTE","PDF_DOCUMENT","INFINITE_CANVAS","PAGED_NOTEBOOK"))
            if (doc.type == "PDF_DOCUMENT") require(doc.paperSize == "PDF") else PaperSize.valueOf(doc.paperSize)
            PageTemplate.valueOf(doc.defaultTemplate)
            doc.defaultBackgroundAsset?.let {
                require(doc.type != "INFINITE_CANVAS")
                assetPath(doc.id,it)
            }
            require(doc.width in 1f..100000f && doc.height in 1f..100000f)
            val rows = grouped.getValue(doc.id)
            if (doc.type == "INFINITE_CANVAS") require(rows.size == 1)
            val origins = mutableSetOf<Int>()
            rows.forEachIndexed { i,p ->
                // M1 intentionally retained sparse ordinals after deleting pages.
                val ordinal = if (doc.type == "NOTE") p.pageIndex >= 0 &&
                    (i == 0 || p.pageIndex > rows[i-1].pageIndex) else p.pageIndex == i
                require(ordinal && p.width in 1f..100000f && p.height in 1f..100000f)
                p.margins.checkSize(p.width,p.height)
                require(p.marginTemplate == p.margins.pattern.name) { "留白底纹不合法" }
                require(doc.type != "INFINITE_CANVAS" || !p.margins.expanded)
                PageTemplate.valueOf(p.template)
                p.backgroundAssetName?.let {
                    require(doc.type != "INFINITE_CANVAS" && p.sourcePdfPageIndex == null)
                    assetPath(doc.id,it)
                }
                p.sourcePdfPageIndex?.let {
                    require(doc.type == "PDF_DOCUMENT" && it in 0 until 20000 && origins.add(it))
                }
            }
        }
        require(externalSources.all { (id,hash) -> id.matches(validId) && id !in docs && hash.matches(Regex("[a-f0-9]{64}")) })
        require(externalSources.keys == excerpt_links.map { it.sourceDocId }.toSet()-docs)
        if (type == BackupType.SINGLE_DOCUMENT) {
            require(document_tags.map { it.tagId }.toSet() == labels)
            require(ancestors(documents.single(),folders).toSet() == folders.toSet())
        }
    }
}

internal fun ancestors(doc: DocumentEntity,folders: List<FolderEntity>): List<FolderEntity> {
    val byId = folders.associateBy { it.id }
    return generateSequence(doc.folderId?.let { byId[it] }) { it.parentId?.let(byId::get) }.toList().asReversed()
}

internal val validId = Regex("[A-Za-z0-9_-]{1,120}")
internal val assetNamePattern = Regex("$validId[.]png")
private val entryName = Regex("documents/$validId/(source[.]pdf|pages/$validId[.]bin|assets/$assetNamePattern)")

internal fun assetPath(document: String, name: String): String {
    require(document.matches(validId) && name.matches(assetNamePattern)) { "图片文件名不合法" }
    return "documents/$document/assets/$name"
}

internal val archiveJson = Json { encodeDefaults = true }
data class ArchiveLimits(val entries: Int=100000,val bytes: Long=4L*1024*1024*1024,
    val manifestBytes: Int=16*1024*1024,val inputBytes: Long=5L*1024*1024*1024)

internal fun File.safeEntry(name: String): File {
    require(name == "manifest.json" || entryName.matches(name)) { "备份路径不合法" }
    val target = File(canonicalFile,name)
    require(target.canonicalFile == target && target.toPath().startsWith(canonicalFile.toPath()))
    return target
}

internal suspend fun InputStream.transferChecked(out: OutputStream?,max: Long): Pair<Long,String> {
    val hash = MessageDigest.getInstance("SHA-256")
    var total = 0L
    val buffer = ByteArray(65536)
    while (true) {
        currentCoroutineContext().ensureActive()
        val n = read(buffer)
        if (n < 0) break
        total += n
        require(total <= max) { "备份超过大小限制" }
        hash.update(buffer,0,n)
        out?.write(buffer,0,n)
    }
    return total to hash.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2,'0') }
}

internal suspend fun File.sha() = inputStream().use { it.transferChecked(null,Long.MAX_VALUE).second }

internal class ZipWriter(private val zip: ZipOutputStream,private val limits: ArchiveLimits) {
    val hashes = linkedMapOf<String,String>()
    private var remaining = limits.bytes

    suspend fun add(name: String,input: InputStream) = input.use {
        require(hashes.size < limits.entries && name !in hashes)
        zip.putNextEntry(ZipEntry(name))
        val (size,digest) = it.transferChecked(zip,remaining)
        remaining -= size
        zip.closeEntry()
        if (name != "manifest.json") hashes[name] = digest
        else require(size <= limits.manifestBytes)
    }
}

internal suspend fun unpack(input: InputStream,stage: File,limits: ArchiveLimits): BackupManifest {
    val archive = File(stage,"input.zip")
    archive.outputStream().use { input.transferChecked(it,limits.inputBytes) }
    val hashes = mutableMapOf<String,String>()
    val entries = mutableMapOf<String,Pair<Long,Long>>()
    var remaining = limits.bytes
    ZipInputStream(archive.inputStream().buffered()).use { zip ->
        while (true) {
            currentCoroutineContext().ensureActive()
            val entry = zip.nextEntry ?: break
            val name = entry.name
            val file = stage.safeEntry(name)
            require(entries.size < limits.entries && name !in entries && !file.exists())
            val max = when {
                name == "manifest.json" -> limits.manifestBytes.toLong()
                name.endsWith(".bin") -> PageCodec.MAX_BYTES.toLong()
                name.endsWith(".png") -> 64L*1024*1024
                else -> remaining
            }
            file.parentFile!!.mkdirs()
            val (size,digest) = file.outputStream().use { output ->
                zip.transferChecked(output,minOf(remaining,max)).also { output.fd.sync() }
            }
            require(size > 0 && size == entry.size)
            entries[name] = size to entry.crc
            if (name != "manifest.json") hashes[name] = digest
            remaining -= size
            zip.closeEntry()
        }
    }
    // Streaming alone accepts a truncated central directory. Cross-check both views.
    ZipFile(archive).use { zip ->
        require(zip.size() == entries.size)
        for (e in zip.entries()) require(entries.remove(e.name) == (e.size to e.crc))
        require(entries.isEmpty())
    }
    val manifest = archiveJson.decodeFromString<BackupManifest>(File(stage,"manifest.json").readBytes().decodeToString(throwOnInvalidSequence=true))
    require(manifest.sha256 == hashes) { "条目或校验和不一致" }
    manifest.validate()
    // A v1 archive may predate the document clocks. Repeated restores of that
    // archive should preserve the same order instead of using import time.
    val fallback = manifest.timestamp.takeIf { it > 0 } ?: System.currentTimeMillis()
    return manifest.copy(documents=manifest.documents.map { it.dated(fallback) })
}
