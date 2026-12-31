package com.inkslate.storage

import androidx.room.withTransaction
import com.inkslate.canvas.*
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.coroutines.*

/** Rows and sparse index updates to publish to every camera AFTER a structural commit. */
data class PageChange(val documentId: String,val rows: List<PageEntity>,val annotations: Map<String,Boolean>)

class PageEdits(private val db: Library,private val store: PageFiles,
                private val checkpoint: (String) -> Unit = {}) {
    private val dao = db.dao()
    private val files = store.files
    private val switch = PageSwitch(files.root,db)

    private fun read(row: PageEntity): PageScene {
        val read = files.read(row.documentId,row.id)
        check(read.status != LoadStatus.DAMAGED && read.status != LoadStatus.RESCUED) {
            "该页原件损坏，已保留原件和恢复副本，请先恢复后再操作"
        }
        val scene = checkNotNull(read.scene) { "未能读取页面" }
        check(scene.width == row.totalW && scene.height == row.totalH) { "页尺寸与笔迹不符" }
        return scene
    }

    /** Null pageId means the whole book. Run the complete preflight without creating a
     * single page file. Then stage one changed scene at a time so long PDFs stay sparse. */
    suspend fun margins(epoch: Long,doc: String,rows: List<PageEntity>,pageId: String?,
                        ratios: MarginRatios): PageChange = withContext(Dispatchers.IO) {
        store.structural(switch) {
            check(epoch == store.generation)
            val book = checkNotNull(dao.document(doc))
            require(!book.isTrashed && book.type != "INFINITE_CANVAS")
            require(rows.isNotEmpty() && rows == dao.pages(doc) && (pageId == null || rows.any { it.id == pageId })) {
                "页面已变化，请重新选择"
            }
            val next = rows.map { row ->
                if (pageId == null || pageId == row.id) row.withMargins(ratios.on(row.width,row.height,row.margins)) else row
            }
            val changed = rows.indices.filter { rows[it] != next[it] }
            if (changed.isEmpty()) return@structural PageChange(doc,rows,emptyMap())
            val onDisk = files.storedPages(doc)
            val annotations = linkedMapOf<String,Boolean>()
            val write = mutableMapOf<String,() -> PageScene>()
            for (i in changed) {
                currentCoroutineContext().ensureActive()
                val row = rows[i]
                val after = next[i]
                annotations[row.id] = false
                if (row.id !in onDisk) continue
                fun shifted() = read(row).reframe(row.width,row.height,row.margins,after.margins)
                annotations[row.id] = shifted().elements.isNotEmpty()
                write[row.id] = ::shifted
            }
            if (0 in changed) store.retireCover(doc)
            switch.install(doc,write,checkpoint) {
                check(dao.pages(doc) == rows && dao.document(doc)?.isTrashed == false) { "页面已变化" }
                dao.revised(doc,changed.map { next[it] })
            }
            store.rewritten(doc,annotations.keys)
            PageChange(doc,next,annotations)
        }
    }

    /** Operates on the durable page, even when its notebook is closed or in trash.
     * A missing card retires its dangling link. Never remove a different incarnation. */
    suspend fun unlink(epoch: Long,link: ExcerptLinkEntity,deleteCard: Boolean): PageChange? =
        withContext(Dispatchers.IO) {
            store.structural(switch) {
                check(epoch == store.generation)
                val current = dao.link(link.excerptId) ?: return@structural null
                check(current.sameCard(link)) { "摘录已变化，请重新选择" }
                val doc = link.targetDocId
                val rows = dao.pages(doc)
                val row = rows.find { it.id == link.targetPageId }
                val write = mutableMapOf<String,() -> PageScene>()
                val annotations = mutableMapOf<String,Boolean>()
                if (row != null) {
                    annotations[row.id] = false
                    if (row.id in files.storedPages(doc)) {
                        val scene = read(row)
                        val next = scene.copy(elements=scene.elements.mapNotNull { element ->
                            if (element !is ExcerptCardElement || element.excerptId != current.excerptId) element
                            else {
                                check(current.sameCard(element.link(doc,row.id))) { "摘录已变化，请重新选择" }
                                if (deleteCard) null else element.asImage()
                            }
                        })
                        // Refresh the backup too: an older generation could still have the card.
                        annotations[row.id] = next.elements.isNotEmpty()
                        write[row.id] = { next }
                    }
                    if (row == rows.first()) store.retireCover(doc)
                }
                switch.install(doc,write,checkpoint) {
                    check(dao.pages(doc) == rows && current.sameCard(dao.link(current.excerptId)))
                    dao.deleteLink(current.excerptId)
                    if (row != null) dao.revised(doc,emptyList())
                }
                store.rewritten(doc,annotations.keys)
                PageChange(doc,rows,annotations)
            }
        }
}

fun needsPageRecovery(root: File) = File(root,"page-edit").exists()

/**
 * Under PageFiles' repository mutex. The fsynced journal precedes every live rename.
 * A second Room marker (independent of library replacement) chooses the generation on
 * restart. A rollback is idempotent: old files disappear only by moving back home.
 */
internal class PageSwitch(root: File,private val db: Library) {
    private val root = root.canonicalFile
    private val stage = File(this.root,"page-edit")
    private val journal = File(stage,"record")
    private val suffixes = listOf("",".bak",".recovery.bin",".recovery.bin.bak")
    private val dao = db.dao()

    private fun live(doc: String,id: String) = root.safeEntry("documents/$doc/pages/$id.bin")
    private fun File.version(suffix: String) = File("$this$suffix").also { require(it == it.canonicalFile) }
    private fun old(file: File) = File(stage,"old-${file.name}")
    private fun fresh(file: File) = File(stage,"new-${file.name}")
    private fun File.replace(target: File) {
        Files.move(toPath(),target.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
    }
    private fun File.sync(bytes: ByteArray) = outputStream().use { it.write(bytes); it.fd.sync() }

    suspend fun recover() {
        if (!stage.exists()) return
        require(stage == stage.canonicalFile && stage.isDirectory)
        if (journal.exists()) {
            val lines = journal.readLines()
            val (token,doc) = lines
            require(token.matches(validId) && doc.matches(validId))
            if (dao.pageMarker() != token) {
                for (line in lines.drop(2)) {
                    val main = live(doc,line.substringBefore(':'))
                    val mask = line.substringAfter(':')
                    require(mask.length == suffixes.size && mask.all { it=='0' || it=='1' })
                    for ((i,suffix) in suffixes.withIndex()) {
                        val file = main.version(suffix)
                        if (mask[i]=='0') Files.deleteIfExists(file.toPath())
                        else if (old(file).exists()) old(file).replace(file)
                        else check(file.isFile)
                    }
                }
            }
            check(journal.delete())
        }
        retireStaging()
    }

    // The live generation is authoritative before housekeeping. A busy file
    // must not turn a successful commit into a failed publication to the panes.
    // Retry at startup / the next structural edit. Never recurse into an obstacle.
    private fun retireStaging() {
        for (file in stage.listFiles() ?: return) {
            if (!file.isFile || Files.isSymbolicLink(file.toPath()) ||
                !(file.name == "pending" || file.name.startsWith("old-") || file.name.startsWith("new-"))) continue
            file.delete()
        }
        stage.delete()
    }

    suspend fun install(doc: String,pages: Map<String,() -> PageScene>,checkpoint: (String) -> Unit,
                        metadata: suspend () -> Unit) {
        if (pages.isEmpty()) return db.withTransaction { metadata() }
        val token = UUID.randomUUID().toString()
        check(stage.mkdir()) { "页面恢复尚未完成，请重新打开应用" }
        try {
            val record = StringBuilder("$token\n$doc\n")
            for ((id,make) in pages) {
                currentCoroutineContext().ensureActive()
                val main = live(doc,id)
                record.append(id).append(':')
                val bytes = PageCodec.encode(make())
                for ((i,suffix) in suffixes.withIndex()) {
                    val file = main.version(suffix)
                    require(!file.exists() || file.isFile)
                    record.append(if (file.isFile) '1' else '0')
                    if (i < 2) fresh(file).sync(bytes)
                }
                record.append('\n')
            }
            val pending = File(stage,"pending")
            pending.sync(record.toString().encodeToByteArray())
            pending.replace(journal)
            checkpoint("prepared")
            db.withTransaction {
                for (id in pages.keys) {
                    currentCoroutineContext().ensureActive()
                    val main = live(doc,id)
                    for (suffix in suffixes) {
                        val file = main.version(suffix)
                        if (file.exists()) file.replace(old(file))
                    }
                    checkpoint("retired")
                    fresh(main).replace(main)
                    val backup = main.version(".bak")
                    fresh(backup).replace(backup)
                    checkpoint("installed")
                }
                metadata()
                dao.mark(RestoreMarker(2,token))
                checkpoint("metadata")
            }
        } catch (failure: Throwable) {
            if (failure !is Exception && failure !is OutOfMemoryError && failure !is StackOverflowError) throw failure
            withContext(NonCancellable) { recover() }
            throw failure
        }
        // Room returned successfully. The token also resolves the journal if
        // the process exits now. Do not re-query Room or roll back this commit.
        try {
            checkpoint("committed")
            if (journal.delete()) retireStaging()
        } catch (_: SecurityException) {
            // A denied cleanup is retried by recover() before the next edit.
        }
    }
}
