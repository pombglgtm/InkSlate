package com.inkslate.notes

import com.inkslate.pdf.PdfTileKey
import java.io.Closeable
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest

/** One collector per attached view. A new viewport cancels the previous batch before
 * the debounce, including requests suspended in the PDF page queue. */
internal class TileRequests<S : Any>(
    dispatcher: CoroutineDispatcher,
    load: suspend (S, List<PdfTileKey>, () -> Unit) -> Unit,
    invalidate: (S) -> Unit,
    failed: (S, Throwable) -> Unit
) : Closeable {
    private class Batch<S>(val source: S, val keys: List<PdfTileKey>)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val latest = MutableStateFlow<Batch<S>?>(null)
    private val ready = MutableStateFlow<Batch<S>?>(null)

    init {
        scope.launch {
            ready.collect { batch ->
                if (batch != null && ready.compareAndSet(batch, null) && batch === latest.value)
                    invalidate(batch.source)
            }
        }
        scope.launch {
            latest.collectLatest { batch ->
                if (batch == null) return@collectLatest
                delay(24)
                fun report(error: Throwable) {
                    if (latest.value === batch) failed(batch.source, error)
                }
                try {
                    load(batch.source, batch.keys) {
                        if (latest.value === batch) ready.value = batch
                    }
                } catch (e: CancellationException) { throw e }
                  catch (e: Exception) { report(e) }
                  catch (e: OutOfMemoryError) { report(e) }
            }
        }
    }

    fun submit(source: S, keys: List<PdfTileKey>) {
        if (keys.isEmpty()) return clear()
        val old = latest.value
        if (old?.source === source && old.keys == keys) return
        latest.value = Batch(source, keys)
    }

    fun clear() { latest.value = null }
    override fun close() {
        clear()
        scope.cancel()
        ready.value = null
    }
}
