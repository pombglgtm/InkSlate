package com.inkslate.storage

import com.inkslate.canvas.PageScene
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One writer per editor. Pending revisions are replaced by identity, only after durable success. */
class PageWriter(
    private val scope: CoroutineScope,
    private val save: suspend (String,PageScene) -> Unit,
    private val error: (Throwable) -> Unit
) {
    private class Pending(val doc: String,val page: PageScene)
    private val pending = linkedMapOf<Pair<String,String>,Pending>()
    private val serial = Mutex()
    private var timer: Job? = null

    @Synchronized fun dirty(doc: String,page: PageScene) {
        pending[doc to page.pageId] = Pending(doc,page)
        timer?.cancel()
        timer = scope.launch {
            delay(320)
            // A later edit may cancel the timer, never an in-flight write.
            scope.launch { tryDrain() }
        }
    }

    private suspend fun drain() = serial.withLock {
        val batch = synchronized(this) { pending.toMap() }
        for ((key,rev) in batch) {
            save(rev.doc,rev.page)
            synchronized(this) { if (pending[key] === rev) pending.remove(key) }
        }
    }

    @Synchronized fun flush(): Deferred<Boolean> {
        timer?.cancel()
        return scope.async { tryDrain() }
    }

    private suspend fun tryDrain(): Boolean = try {
        drain()
        true
    } catch (e: CancellationException) { throw e }
      catch (e: Exception) { error(e); false }
}
