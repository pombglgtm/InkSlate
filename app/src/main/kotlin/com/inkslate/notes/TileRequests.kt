package com.inkslate.notes

import com.inkslate.pdf.PdfRasterKey
import java.io.Closeable
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest

/** One collector per attached view. A new viewport cancels the previous batch before
 * the debounce, including requests suspended in the PDF page queue. */
internal class TileRequests<S : Any>(
    dispatcher: CoroutineDispatcher,
    load: suspend (S, List<PdfRasterKey>, () -> Unit) -> Unit,
    invalidate: (S) -> Unit,
    failed: (S, Throwable) -> Unit
) : Closeable {
    private class Batch<S>(val source: S, val keys: List<PdfRasterKey>)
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
                fun report(error: Throwable) {
                    // A later explicit request for exactly the same view may retry the failure.
                    if (latest.compareAndSet(batch, null)) failed(batch.source, error)
                }
                try {
                    fun notifyReady() {
                        if (latest.value === batch) ready.value = batch
                    }
                    val (previews, patches) = batch.keys.partition { it.preview }
                    if (patches.isNotEmpty() && previews.isNotEmpty()) {
                        load(batch.source, previews, ::notifyReady)
                    }
                    // A moving viewport needs the page preview. The exact crop can wait
                    // until the latest transform has survived several input samples.
                    delay(36)
                    load(batch.source, patches.ifEmpty { previews }, ::notifyReady)
                } catch (e: CancellationException) { throw e }
                  catch (e: Exception) { report(e) }
                  catch (e: OutOfMemoryError) { report(e) }
            }
        }
    }

    fun submit(source: S, keys: List<PdfRasterKey>) {
        if (!scope.isActive) return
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
