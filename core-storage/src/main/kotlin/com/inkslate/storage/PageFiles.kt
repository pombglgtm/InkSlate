package com.inkslate.storage

import com.inkslate.canvas.PageScene
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class FirstSheet(val document: DocumentEntity,val page: PageEntity,val scene: PageScene)

/**
 * Serializes the Room membership check and file operations across editor lifetimes.
 * Owned by the application repository, with no pane, scene or history fields.
 * Call from IO. After metadata removal, delayed saves are obsolete.
 */
class PageFiles(
    internal val files: AtomicPageFileStore,
    private val dao: LibraryDao? = null,
    private val invalidateCover: (String?) -> Unit = {},
    private val exists: suspend (String,String) -> Boolean
) {
    constructor(files: AtomicPageFileStore,dao: LibraryDao,invalidateCover: (String?) -> Unit = {}) :
        this(files,dao,invalidateCover,dao::exists)

    private val lock = Mutex()
    private var interrupted: PageSwitch? = null

    // A disk fault can block the rollback itself. No reader, writer or backup
    // may observe a mixture of the new files and the old Room rows.
    private suspend inline fun <T> access(block: () -> T): T = lock.withLock {
        interrupted?.let { it.recover(); interrupted = null }
        block()
    }

    internal suspend fun <T> structural(switch: PageSwitch,block: suspend () -> T): T = access {
        switch.recover()
        try { block() }
        catch (e: Throwable) {
            if (needsPageRecovery(files.root)) interrupted = switch
            when (e) {
                is OutOfMemoryError -> throw IllegalStateException("内存不足，请关闭其他笔记后重试",e)
                is StackOverflowError -> throw IllegalStateException("页面结构异常，无法完成操作",e)
                else -> throw e
            }
        }
    }

    // The same immutable card may return through editor undo after a save removed its link.
    // A different page, attachment or newly created card cannot inherit this note.
    private val removedNotes = LinkedHashMap<String,ExcerptLinkEntity>()
    // A drained editor adopts the new revision on publication. A late writer from
    // a closed window must not replace a reframed page or restore a removed card.
    private val revisions = java.util.concurrent.ConcurrentHashMap<String,Long>()
    fun revision(doc: String) = revisions[doc] ?: 0L
    internal fun retireCover(doc: String) = invalidateCover(doc)
    internal fun rewritten(doc: String,pages: Set<String>) {
        revisions[doc] = revision(doc)+1
        removedNotes.values.removeAll { it.targetPageId in pages }
    }

    @Volatile var generation = 0L
        private set
    internal suspend fun <T> exclusive(block: suspend () -> T): T = access { block() }
    internal fun replaced(single: String?) {
        if (single == null) { generation++; removedNotes.clear(); revisions.clear() }
        invalidateCover(single)
    }

    // Read only page one under the repository mutex. All decoding of PDF/images and
    // thumbnail rasterization happens after this lock has been released.
    suspend fun firstSheet(doc: String): FirstSheet? = access {
        val document = dao?.document(doc) ?: return null
        val first = dao.firstPage(doc) ?: return null
        val read = files.read(doc,first.id)
        if (read.status == LoadStatus.DAMAGED) return null
        FirstSheet(document,first,read.scene ?: PageScene(first.id,first.totalW,first.totalH))
    }

    /** Retire the old cover before committing a new first page. Any new reader will
     * wait for the edit, including a failed edit whose previous content stays valid. */
    suspend fun editPages(epoch: Long,doc: String,coverChanged: Boolean,removed: String? = null,
                          write: suspend () -> Unit) = access {
        check(epoch == generation) { "旧会话已关闭" }
        if (coverChanged) invalidateCover(doc)
        write()
        if (removed != null) files.deletePage(doc,removed)
    }

    suspend fun updateNote(epoch: Long,link: ExcerptLinkEntity,text: String) = access {
        check(epoch == generation) { "旧会话已关闭" }
        checkNotNull(dao).updateNote(link,text)
    }

    suspend fun index(epoch: Long,page: PageEntity,text: String) = access {
        if (epoch == generation) dao?.indexPage(page,text)
    }

    suspend fun save(doc: String,scene: PageScene) = save(generation,doc,scene)

    suspend fun save(epoch: Long,doc: String,scene: PageScene,expectedRevision: Long = revision(doc)) = access {
        check(epoch == generation && expectedRevision == revision(doc)) { "旧会话已关闭" }
        if (exists(doc,scene.pageId)) {
            if (dao?.firstPage(doc)?.id == scene.pageId) invalidateCover(doc)
            // A rescue is durable only after write() has verified the separate copy.
            // Refresh its clock/index too, then pass the original warning to PageWriter.
            val rescued = try { files.write(doc,scene); null } catch (e: DamagedPageException) { e }
            dao?.syncPage(doc,scene,saved=true,undoNotes=removedNotes)?.forEach {
                removedNotes[it.excerptId] = it
                if (removedNotes.size > 512) removedNotes.remove(removedNotes.keys.first())
            }
            scene.cards.forEach { removedNotes.remove(it.excerptId) }
            if (rescued != null) throw rescued
        }
    }

    // The atomic file is authoritative. Repair a crash between fsync and FTS
    // commit (or backup recovery) on the first search of each editor session.
    suspend fun reconcileNotes(doc: String,pages: List<String>): Int {
        if (dao == null) return 0
        currentCoroutineContext().ensureActive()
        // Even a 10,000-page PDF generally has only a handful of page files.
        // Also visit stale note rows whose last copy is now missing.
        val candidates = access { files.storedPages(doc) + dao.annotationPages(doc) }
        val relevant = pages.filter { it in candidates }
        for (id in relevant) {
            currentCoroutineContext().ensureActive()
            access {
                if (exists(doc,id)) {
                    val scene = files.read(doc,id).scene
                    if (scene != null) dao.syncPage(doc,scene) else dao.indexNotes(doc,id,emptyList())
                }
            }
        }
        return relevant.size
    }

    /** Only candidates with a main, backup or rescue file need decoding. Release the
     * repository mutex between pages so saves and interactive reads take precedence. */
    suspend fun annotatedPages(epoch: Long,doc: String,pages: Set<String>): Set<String> {
        val candidates = access {
            check(epoch == generation) { "旧会话已关闭" }
            files.storedPages(doc).intersect(pages)
        }
        val hits = mutableSetOf<String>()
        for (id in candidates) {
            currentCoroutineContext().ensureActive()
            access {
                check(epoch == generation) { "旧会话已关闭" }
                if (exists(doc,id)) {
                    val read = files.read(doc,id)
                    check(read.status != LoadStatus.DAMAGED) { "有页面损坏，未能核实批注" }
                    if (read.scene?.elements?.isNotEmpty() == true) hits.add(id)
                }
            }
        }
        return hits
    }

    suspend fun read(doc: String,page: String): PageRead = access {
        require(exists(doc,page)) { "页面已删除" }
        files.read(doc,page)
    }

    suspend fun deletePage(doc: String,page: String,removeMetadata: suspend () -> Unit) = access {
        if (dao?.firstPage(doc)?.id == page) invalidateCover(doc)
        removeMetadata()
        files.deletePage(doc,page)
    }

    suspend fun deleteDocuments(removeMetadata: suspend () -> List<String>) = access {
        val removed = removeMetadata()
        removedNotes.values.removeAll { it.targetDocId in removed || it.sourceDocId in removed }
        removed.forEach(invalidateCover)
        removed.forEach(files::deleteDocument)
    }
}
