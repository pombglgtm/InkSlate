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
    private var checkpoint: Job? = null

    @Synchronized fun dirty(doc: String,page: PageScene) {
        pending[doc to page.pageId] = Pending(doc,page)
        timer?.cancel()
        timer = scope.launch { delay(320); flush() }
        // Keep continuous fast writing from postponing persistence indefinitely.
        if (checkpoint == null) checkpoint = scope.launch { delay(2000); flush() }
    }

    @Synchronized fun flush(): Deferred<Boolean> {
        timer?.cancel()
        checkpoint?.cancel()
        timer = null
        checkpoint = null
        // The job belongs to the IO scope, outside either cancellable timer.
        return scope.async { drain() }
    }

    private suspend fun drain(): Boolean = serial.withLock {
        var ok = true
        val batch = synchronized(this) { pending.toMap() }
        for ((key,rev) in batch) {
            try {
                save(rev.doc,rev.page)
                synchronized(this) { if (pending[key] === rev) pending.remove(key) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Retain this revision for retry and let other documents make progress.
                ok = false
                error(e)
            }
        }
        ok
    }
}
