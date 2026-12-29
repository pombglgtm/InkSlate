package com.inkslate.storage

import com.inkslate.canvas.PageScene
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Serializes the Room membership check and file operations across editor lifetimes.
 * Owned by the application repository, with no pane, scene or history fields.
 * Call from IO. After metadata removal, delayed saves are obsolete.
 */
class PageFiles(
    private val files: AtomicPageFileStore,
    private val dao: LibraryDao? = null,
    private val exists: suspend (String,String) -> Boolean
) {
    constructor(files: AtomicPageFileStore,dao: LibraryDao) : this(files,dao,dao::exists)

    private val lock = Mutex()
    @Volatile var generation = 0L
        private set
    internal suspend fun <T> exclusive(block: suspend () -> T): T = lock.withLock { block() }
    internal fun replaced() { generation++ }

    suspend fun index(epoch: Long,page: PageEntity,text: String) = lock.withLock {
        if (epoch == generation) dao?.indexPage(page,text)
    }

    suspend fun save(doc: String,scene: PageScene) = save(generation,doc,scene)

    suspend fun save(epoch: Long,doc: String,scene: PageScene) = lock.withLock {
        check(epoch == generation) { "旧会话已关闭" }
        if (exists(doc,scene.pageId)) {
            files.write(doc,scene)
            dao?.syncPage(doc,scene)
        }
    }

    // The atomic file is authoritative. Repair a crash between fsync and FTS
    // commit (or backup recovery) on the first search of each editor session.
    suspend fun reconcileNotes(doc: String,pages: List<String>): Int {
        if (dao == null) return 0
        currentCoroutineContext().ensureActive()
        // Even a 10,000-page PDF generally has only a handful of page files.
        // Also visit stale note rows whose last copy is now missing.
        val candidates = files.storedPages(doc) + dao.annotationPages(doc)
        val relevant = pages.filter { it in candidates }
        for (id in relevant) {
            currentCoroutineContext().ensureActive()
            lock.withLock {
                if (exists(doc,id)) {
                    val scene = files.read(doc,id).scene
                    if (scene != null) dao.syncPage(doc,scene) else dao.indexNotes(doc,id,emptyList())
                }
            }
        }
        return relevant.size
    }

    suspend fun read(doc: String,page: String): PageRead = lock.withLock {
        require(exists(doc,page)) { "页面已删除" }
        files.read(doc,page)
    }

    suspend fun deletePage(doc: String,page: String,removeMetadata: suspend () -> Unit) = lock.withLock {
        removeMetadata()
        files.deletePage(doc,page)
    }

    suspend fun deleteDocuments(removeMetadata: suspend () -> List<String>) = lock.withLock {
        removeMetadata().forEach(files::deleteDocument)
    }
}
