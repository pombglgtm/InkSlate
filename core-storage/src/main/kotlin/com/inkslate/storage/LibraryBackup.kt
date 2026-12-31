package com.inkslate.storage

import androidx.room.withTransaction
import com.inkslate.canvas.*
import java.io.*
import java.nio.file.Files
import java.util.UUID
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.*
import kotlinx.serialization.encodeToString

typealias ExtractPdf = suspend (File,List<PageEntity>,suspend (PageEntity,String) -> Unit) -> Unit

private fun PageEntity.path() = "documents/$documentId/pages/$id.bin"
private fun source(id: String) = "documents/$id/source.pdf"
private fun PageScene.assets(doc: String) = images.map { assetPath(doc,it.assetName) }

private fun backgrounds(docs: List<DocumentEntity>, pages: List<PageEntity>) = buildSet {
    for (d in docs) d.defaultBackgroundAsset?.let { add(assetPath(d.id,it)) }
    for (p in pages) p.backgroundAssetName?.let { add(assetPath(p.documentId,it)) }
}
private fun File.scene(row: PageEntity): PageScene {
    val scene = PageCodec.decode(safeEntry(row.path()).readBytes())
    require(scene.pageId == row.id && scene.width == row.totalW && scene.height == row.totalH)
    return scene
}

/** All entry points run under the same repository mutex as page saves and PDF indexing. */
class LibraryBackup(
    private val root: File,private val db: Library,private val files: PageFiles,
    private val extract: ExtractPdf,private val limits: ArchiveLimits = ArchiveLimits(),
    private val checkpoint: (String) -> Unit = {}
) {
    private val dao = db.dao()

    suspend fun export(output: File,single: String? = null) = withContext(Dispatchers.IO) {
        files.exclusive {
            db.withTransaction {
                val docs = dao.allDocs().filter { single == null || it.id == single }
                val ids = docs.map { it.id }.toSet()
                val pages = dao.allPages().filter { it.documentId in ids }
                val folders = dao.allFolders()
                val assignments = dao.allAssignments().filter { it.documentId in ids }
                val labels = assignments.map { it.tagId }.toSet()
                val type = if (single == null) BackupType.FULL_LIBRARY else BackupType.SINGLE_DOCUMENT
                val store = AtomicPageFileStore(root)
                val papers = backgrounds(docs,pages)
                val assets = papers.toMutableSet()
                val links = mutableListOf<ExcerptLinkEntity>()
                val external = mutableMapOf<String,String>()
                ZipOutputStream(output.outputStream().buffered()).use { zip ->
                    val writer = ZipWriter(zip,limits)
                    for (doc in docs) if (doc.type == "PDF_DOCUMENT") {
                        val path = source(doc.id)
                        writer.add(path,root.safeEntry(path).inputStream())
                    }
                    for (page in pages) {
                        currentCoroutineContext().ensureActive()
                        val read = store.read(page.documentId,page.id)
                        check(read.status != LoadStatus.DAMAGED) { "页面损坏，无法完整备份" }
                        val scene = read.scene ?: PageScene(page.id,page.totalW,page.totalH)
                        require(scene.width == page.totalW && scene.height == page.totalH)
                        writer.add(page.path(),if (read.status == LoadStatus.OK) root.safeEntry(page.path()).inputStream()
                            else PageCodec.encode(scene).inputStream())
                        assets.addAll(scene.assets(page.documentId))
                        for (card in scene.cards) {
                            if (dao.hasOrigin(card.sourceDocId,card.sourcePageIndex)) {
                                links.add(card.link(page.documentId,page.id).withSavedNote(dao.link(card.excerptId)))
                                if (card.sourceDocId !in ids) external.getOrPut(card.sourceDocId) {
                                    root.safeEntry(source(card.sourceDocId)).sha()
                                }
                            }
                        }
                    }
                    for (asset in assets) {
                        val file = root.safeEntry(asset)
                        if (asset in papers) validatePaper(file)
                        writer.add(asset,file.inputStream())
                    }
                    val manifest = BackupManifest(1,type,System.currentTimeMillis(),
                        if (single == null) folders else ancestors(docs.single(),folders),docs,pages,
                        dao.allTags().filter { single == null || it.id in labels },assignments,links,writer.hashes,external)
                    manifest.validate()
                    writer.add("manifest.json",archiveJson.encodeToString(manifest).byteInputStream())
                }
            }
        }
    }

    /** Close editors only after this archive passes validation. The caller freezes input
     * and drains all writers before entering this operation. */
    suspend fun restore(input: InputStream,allowFull: Boolean,beforeInstall: suspend (BackupType) -> Unit = {}): BackupType =
        withContext(Dispatchers.IO) {
            val stage = Files.createTempDirectory(root.toPath(),"import-").toFile()
            try {
                val m = unpack(input,stage,limits)
                val full = m.type == BackupType.FULL_LIBRARY
                require(!full || allowFull) { "需要确认整库替换" }
                validateContents(stage,m)
                currentCoroutineContext().ensureActive()
                beforeInstall(m.type)
                files.exclusive {
                    recoverLibrary(root,db)
                    val ready = if (full) m else remap(stage,m)
                    currentCoroutineContext().ensureActive()
                    checkpoint("validated")
                    withContext(NonCancellable) {
                        val single = if (full) null else ready.documents.single().id
                        RestoreSwitch(root,db).install(stage,single,{ phase ->
                            if (phase == "committed") files.replaced(single)
                            checkpoint(phase)
                        }) {
                            if (full) {
                                dao.wipeSearch()
                                dao.wipeDocuments()
                                dao.wipeTags()
                                dao.wipeFolders()
                            }
                            val children = ready.folders.groupBy { it.parentId }
                            val ids = ready.folders.map { it.id }.toSet()
                            val todo = ArrayDeque(ready.folders.filter { it.parentId !in ids })
                            while (todo.isNotEmpty()) {
                                val folder = todo.removeFirst()
                                dao.insertFolder(folder)
                                children[folder.id]?.let { todo.addAll(it) }
                            }
                            ready.tags.forEach { dao.addTag(it) }
                            ready.documents.forEach { dao.insertDocument(it) }
                            ready.document_tags.forEach { dao.assign(it) }
                            dao.insertPages(ready.pages)
                            for (row in ready.pages) {
                                val scene = stage.scene(row)
                                dao.indexNotes(row.documentId,row.id,scene.elements.filterIsInstance<TextElement>().map { it.markdownText })
                                if (row.sourcePdfPageIndex != null) dao.indexPage(row,File(stage,"text-${row.id}").readText())
                            }
                            ready.excerpt_links.forEach { dao.insertLink(it) }
                        }
                    }
                }
                m.type
            } finally { stage.deleteRecursively() }
        }

    private suspend fun validateContents(stage: File,m: BackupManifest) {
        val required = mutableSetOf<String>()
        val origins = m.pages.mapNotNull { p -> p.sourcePdfPageIndex?.let { p.documentId to it } }.toSet()
        val links = m.excerpt_links.associateBy { it.excerptId }.toMutableMap()
        val cards = mutableSetOf<String>()
        val images = backgrounds(m.documents,m.pages).toMutableSet()
        for (image in images) {
            currentCoroutineContext().ensureActive()
            require(image in m.sha256) { "备份缺少底图" }
            validatePaper(stage.safeEntry(image))
        }
        for (p in m.pages) {
            currentCoroutineContext().ensureActive()
            required.add(p.path())
            val scene = stage.scene(p)
            for (card in scene.cards) {
                require(cards.add(card.excerptId) && card.excerptId.matches(validId) && card.createdAt >= 0)
                require(card.sourceDocId.isEmpty() || card.sourceDocId.matches(validId))
                val link = links.remove(card.excerptId)
                if (card.sourceDocId to card.sourcePageIndex in origins || link != null && card.sourceDocId in m.externalSources) {
                    require(card.assetName.isNotEmpty() && card.link(p.documentId,p.id) == link?.copy(note=""))
                } else require(link == null)
            }
            for (name in scene.assets(p.documentId)) {
                stage.safeEntry(name)
                if (images.add(name)) ImageAssets(stage,p.documentId).read(name.substringAfterLast('/'),64)
            }
        }
        required.addAll(images)
        require(links.isEmpty())
        val grouped = m.pages.groupBy { it.documentId }
        var textBytes = 0L
        for (doc in m.documents) if (doc.type == "PDF_DOCUMENT") {
            required.add(source(doc.id))
            val rows = grouped.getValue(doc.id).filter { it.sourcePdfPageIndex != null }
            val pending = rows.toMutableSet()
            extract(stage.safeEntry(source(doc.id)),rows) { page,text ->
                require(pending.remove(page))
                textBytes += text.encodeToByteArray().size
                require(textBytes <= limits.bytes)
                File(stage,"text-${page.id}").writeText(text)
            }
            require(pending.isEmpty())
        }
        require(required == m.sha256.keys) { "有缺失或多余文件" }
    }

    private suspend fun remap(stage: File,m: BackupManifest): BackupManifest {
        fun fresh() = UUID.randomUUID().toString()
        val doc = m.documents.single()
        val allDocs = dao.documentIds().toSet()
        val dirs = dao.allFolders().associateBy { it.id }
        val copy = doc.id in allDocs || doc.id in dirs || File(root,"documents/${doc.id}").exists()
        val id = if (copy) fresh() else doc.id
        val dirMap = mutableMapOf<String,String>()
        val folders = mutableListOf<FolderEntity>()
        for (folder in ancestors(doc,m.folders)) {
            val next = folder.copy(parentId=folder.parentId?.let(dirMap::getValue))
            val key = when {
                next == dirs[folder.id] -> folder.id
                folder.id in dirs || folder.id in allDocs -> fresh()
                else -> folder.id
            }
            if (key !in dirs) folders.add(next.copy(id=key))
            dirMap[folder.id] = key
        }
        val tags = dao.allTags()
        val tagMap = mutableMapOf<String,String>()
        val newTags = mutableListOf<TagEntity>()
        for (tag in m.tags) {
            val same = tags.firstOrNull { it.title == tag.title }
            val key = same?.id ?: if (tags.any { it.id == tag.id }) fresh() else tag.id
            tagMap[tag.id] = key
            if (same == null) newTags.add(tag.copy(id=key))
        }
        val existing = dao.allPages()
        val pageIds = existing.map { it.id }.toSet()
        val taken = dao.links().mapTo(mutableSetOf()) { it.excerptId }
        // Detached cards have no link row but still own their IDs.
        val store = AtomicPageFileStore(root)
        for ((owner,rows) in existing.groupBy { it.documentId }) {
            val onDisk = store.storedPages(owner)
            for (p in rows) if (p.id in onDisk) {
                currentCoroutineContext().ensureActive()
                store.read(owner,p.id).scene?.cards?.mapTo(taken) { it.excerptId }
            }
        }
        val resolved = m.externalSources.filter { (origin,hash) ->
            val pdf = root.safeEntry(source(origin))
            origin in allDocs && pdf.isFile && pdf.sha() == hash
        }.keys
        val validLinks = m.excerpt_links.associateBy { it.excerptId }
        val links = mutableListOf<ExcerptLinkEntity>()
        val pages = m.pages.map { page ->
            val key = if (copy || page.id in pageIds) fresh() else page.id
            val scene = stage.scene(page)
            val items = scene.elements.map element@{ item ->
                if (item !is ExcerptCardElement) return@element item
                val ref = validLinks[item.excerptId]
                val origin = when {
                    ref == null -> ""
                    ref.sourceDocId == doc.id -> id
                    ref.sourceDocId in resolved && dao.hasOrigin(ref.sourceDocId,ref.sourcePageIndex) -> ref.sourceDocId
                    else -> ""
                }
                item.copy(excerptId=if (copy || item.excerptId in taken) fresh() else item.excerptId,
                    sourceDocId=origin,detachedNote=if (origin.isEmpty()) ref?.note ?: item.detachedNote else ""
                ).also { if (origin.isNotEmpty()) links.add(it.link(id,key).copy(note=checkNotNull(ref).note)) }
            }
            if (key != page.id || items != scene.elements) {
                val old = stage.safeEntry(page.path())
                val out = File(old.parentFile,"$key.bin")
                out.outputStream().use { it.write(PageCodec.encode(scene.copy(pageId=key,elements=items))); it.fd.sync() }
                if (old != out) check(old.delete())
                if (page.sourcePdfPageIndex != null && key != page.id)
                    check(File(stage,"text-${page.id}").renameTo(File(stage,"text-$key")))
            }
            page.copy(id=key,documentId=id)
        }
        if (copy) check(File(stage,"documents/${doc.id}").renameTo(File(stage,"documents/$id")))
        return m.copy(documents=listOf(doc.copy(id=id,folderId=doc.folderId?.let(dirMap::getValue))),
            folders=folders,pages=pages,tags=newTags,excerpt_links=links,
            document_tags=m.document_tags.map { DocumentTagCrossRef(id,tagMap.getValue(it.tagId)) })
    }
}
