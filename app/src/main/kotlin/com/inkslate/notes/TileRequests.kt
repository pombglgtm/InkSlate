package com.inkslate.notes

import com.inkslate.canvas.ViewportTransform
import com.inkslate.pdf.PdfRasterKey
import java.io.Closeable
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** One owner per attached view. Only the cache notification crosses threads. A pan
 * replaces the trailing job, never an in-flight draw of the same whole pages. */
internal class TileRequests<S : Any>(
    private val dispatcher: CoroutineDispatcher,
    private val load: suspend (S, List<PdfRasterKey>, () -> Unit) -> Unit,
    private val invalidate: (S) -> Unit,
    private val failed: (S, Throwable) -> Unit,
    private val current: (S, Long) -> Boolean = { _, _ -> true }
) : Closeable {
    private var session: Session? = null
    private var closed = false

    private inner class Session(val source: S, val generation: Long) {
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val ready = MutableStateFlow<Any?>(null)
        var visible: Job? = null
        var settled: Job? = null
        var pages = emptySet<PdfRasterKey>()
        var details = emptyList<PdfRasterKey>()
        var neighbours = emptyList<PdfRasterKey>()
        var camera: ViewportTransform? = null

        init {
            scope.launch {
                ready.collect { pending ->
                    if (pending != null && ready.compareAndSet(pending, null) && valid())
                        invalidate(source)
                }
            }
        }

        private fun valid() = session === this && current(source, generation)

        // The renderer decides whether a completed native draw is still publishable.
        // A changed crop must not suppress a notification for pixels already in the cache.
        suspend fun draw(keys: List<PdfRasterKey>) {
            if (keys.isNotEmpty() && valid()) load(source, keys) { ready.update { it ?: Any() } }
        }

        fun job(block: suspend () -> Unit) = scope.launch(start = CoroutineStart.LAZY) {
            fun report(error: Throwable) {
                if (isActive && valid()) {
                    clear()
                    failed(source, error)
                }
            }
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { report(e) }
            catch (e: OutOfMemoryError) { report(e) }
        }

        fun update(keys: List<PdfRasterKey>, prefetch: List<PdfRasterKey>, viewport: ViewportTransform?) {
            val (previews, crops) = keys.partition { it.preview }
            val next = previews.toSet()
            if (next == pages && crops == details && prefetch == neighbours && camera == viewport) return
            settled?.cancel()
            if (next != pages) {
                visible?.cancel()
                pages = next
                visible = if (next.isEmpty()) null else job { draw(previews) }
            }
            details = crops
            neighbours = prefetch
            camera = viewport
            val first = visible
            settled = if (crops.isEmpty() && prefetch.isEmpty()) null else job {
                // Count from the last input sample, not from the end of a slow preview.
                delay(75)
                first?.join()
                draw(crops)
                currentCoroutineContext().ensureActive()
                draw(prefetch)
            }
            visible?.start()
            settled?.start()
        }
    }

    fun submit(source: S, keys: List<PdfRasterKey>, prefetch: List<PdfRasterKey> = emptyList(),
               viewport: ViewportTransform? = null, generation: Long = 0) {
        if (closed) return
        if (keys.isEmpty() && prefetch.isEmpty()) return clear()
        if (session?.source !== source || session?.generation != generation) {
            clear()
            session = Session(source, generation)
        }
        session?.update(keys, prefetch, viewport)
    }

    fun clear() {
        val old = session ?: return
        session = null
        old.scope.cancel()
    }

    override fun close() {
        closed = true
        clear()
    }
}
