package com.inkslate.storage

import com.inkslate.canvas.PageScene
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.*
import kotlinx.coroutines.future.asCompletableFuture
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class FlushResult(val canNavigate: Boolean) {
    SAVED(true), DAMAGED_WITH_COPY(true), FAILED(false), TIMED_OUT(false), CANCELLED(false)
}

/** One writer per open document. Pending revisions are replaced by identity, only after durable success. */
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

    fun flush(): Deferred<Boolean> = submit { it == FlushResult.SAVED }

    fun flushForNavigation(): Deferred<FlushResult> = submit { it }

    /**
     * The owner supplies an independent IO scope. A bounded get never cancels the IO job,
     * runs its work on the waiting thread, or requires the UI error callback to run.
     */
    fun flushBlocking(timeoutMs: Long = 1500L): FlushResult {
        val completion = flushForNavigation().asCompletableFuture()
        return try {
            completion.get(timeoutMs.coerceAtLeast(0L),TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            FlushResult.TIMED_OUT
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            FlushResult.CANCELLED
        } catch (_: CancellationException) {
            FlushResult.CANCELLED
        } catch (e: ExecutionException) {
            error(e.cause ?: e)
            FlushResult.FAILED
        }
    }

    @Synchronized private fun <T> submit(map: (FlushResult) -> T): Deferred<T> {
        timer?.cancel()
        checkpoint?.cancel()
        timer = null
        checkpoint = null
        // Cancelling an observer (e.g. a replaced page loader) cannot cancel the IO job.
        val completion = CompletableDeferred<T>()
        val io = scope.async { completion.complete(map(drain())) }
        io.invokeOnCompletion { cause ->
            if (cause != null) completion.completeExceptionally(cause)
        }
        return completion
    }

    private suspend fun drain(): FlushResult = serial.withLock {
        var result = FlushResult.SAVED
        var issue: Exception? = null
        val batch = synchronized(this) { pending.toMap() }
        for ((key,rev) in batch) {
            try {
                save(rev.doc,rev.page)
            } catch (e: DamagedPageException) {
                // A separately verified copy is durable. A different failed page still blocks exit.
                if (result == FlushResult.SAVED) {
                    result = FlushResult.DAMAGED_WITH_COPY
                    issue = e
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Retain this revision for retry and let other documents make progress.
                result = FlushResult.FAILED
                issue = e
                continue
            }
            synchronized(this) { if (pending[key] === rev) pending.remove(key) }
        }
        issue?.let(error)
        result
    }
}
