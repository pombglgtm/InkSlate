package com.inkslate.notes

import com.inkslate.pdf.PdfTileKey
import java.io.Closeable
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** Owned by one view on its UI dispatcher. PDFium runs on IO. Coalesce publication
 * notifications, never debounce visible work on the camera's floating-point offset. */
internal class TileRequests<S : Any>(
    private val dispatcher: CoroutineDispatcher,
    private val load: suspend (S, List<PdfTileKey>, () -> Unit) -> Unit,
    private val invalidate: (S) -> Unit,
    private val failed: (S, Throwable) -> Unit,
    private val current: (S, Long) -> Boolean = { _, _ -> true }
) : Closeable {
    private var session: Session? = null
    private var closed = false

    private inner class Session(val source: S, val generation: Long) {
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val ready = MutableStateFlow<Any?>(null)
        val previewsInFlight = mutableMapOf<PdfTileKey,Job>()
        var visible = emptyList<Job>()
        var streaming: Job? = null
        var background: Job? = null
        var pages = emptySet<PdfTileKey>()
        var details = emptyList<PdfTileKey>()
        private var detailVersion = 0L
        var neighbours = emptyList<PdfTileKey>()
        var drawing = emptyList<PdfTileKey>()

        init {
            scope.launch {
                ready.collect { publish() }
            }
        }

        private fun publish() {
            val token = ready.value ?: return
            if (ready.compareAndSet(token,null) && valid()) invalidate(source)
        }

        private fun valid() = session === this && current(source, generation)

        // The renderer decides whether a completed native draw is still publishable.
        // A changed crop must not suppress a notification for pixels already in the cache.
        suspend fun draw(keys: List<PdfTileKey>) {
            if (keys.isNotEmpty() && valid()) {
                load(source,keys) { ready.update { it ?: Any() } }
                // A cache hit can complete synchronously on Main. Flush P1 before
                // starting P2 even if the collector hasn't taken its UI turn.
                publish()
            }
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

        fun update(keys: List<PdfTileKey>, prefetch: List<PdfTileKey>) {
            val (previews, tiles) = keys.partition { it.preview }
            val next = previews.toSet()
            val pageChange = next != pages
            val detailChange = tiles != details
            val changed = pageChange || detailChange
            if (!changed && prefetch == neighbours) return
            if (pageChange) {
                // Adding/removing a sliver of a neighbour must not restart the page
                // still in view. Retain a native batch while any of its pages is live.
                previewsInFlight.entries.removeAll { it.key !in next || !it.value.isActive }
                visible.filterNot { it in previewsInFlight.values }.forEach { it.cancel() }
                val added = previews.filterNot { it in pages }
                pages = next
                val worker = if (added.isEmpty()) null else job { draw(added) }
                if (worker!=null) added.forEach { previewsInFlight[it] = worker }
                visible = previewsInFlight.values.distinct()
                worker?.start()
            }
            background?.cancel()
            if (detailChange) detailVersion++
            details = tiles
            neighbours = prefetch
            if (changed) {
                // Keep the live batch across overlapping pans. PdfTiles checks the live
                // set between native calls. Only one latest follow-up can accumulate.
                val live = tiles.toHashSet()
                if (drawing.none { it in live }) streaming?.cancel()
                if (streaming?.isActive != true) {
                    streaming = if (tiles.isEmpty()) null else job {
                        while (true) {
                            val first = visible
                            first.joinAll()
                            if (first !== visible) continue
                            // A pan away and back can skip a tile during this draw
                            // even though the final list equals the starting list.
                            val version = detailVersion
                            drawing = details
                            draw(drawing)
                            if (version == detailVersion) break
                        }
                    }
                    streaming?.start()
                }
            }
            if (prefetch.isNotEmpty()) {
                background = job {
                    visible.joinAll()
                    streaming?.join()
                    draw(prefetch)
                }
                background?.start()
            }
        }
    }

    fun submit(source: S, keys: List<PdfTileKey>, prefetch: List<PdfTileKey> = emptyList(),
               generation: Long = 0) {
        if (closed) return
        if (keys.isEmpty() && prefetch.isEmpty()) return clear()
        if (session?.source !== source || session?.generation != generation) {
            clear()
            session = Session(source, generation)
        }
        session?.update(keys, prefetch)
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
