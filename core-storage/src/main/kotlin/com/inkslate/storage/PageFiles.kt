package com.inkslate.storage

import com.inkslate.canvas.PageScene
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Serializes the Room membership check and file operations across editor lifetimes.
 * Owned by the application repository, with no pane, scene or history fields.
 * Call from IO. After metadata removal, delayed saves are obsolete.
 */
class PageFiles(
    private val files: AtomicPageFileStore,
    private val exists: suspend (String,String) -> Boolean
) {
    private val lock = Mutex()

    suspend fun save(doc: String,scene: PageScene) = lock.withLock {
        if (exists(doc,scene.pageId)) files.write(doc,scene)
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
