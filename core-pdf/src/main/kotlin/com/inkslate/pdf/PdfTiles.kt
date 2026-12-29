package com.inkslate.pdf

import android.graphics.*
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.inkslate.canvas.Bounds
import java.io.Closeable
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.*

internal fun openRenderer(file: File): PdfRenderer {
    val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    try {
        return PdfRenderer(fd) // Renderer takes ownership on success.
    } catch (e: Throwable) {
        fd.close()
        throw e
    }
}

internal fun PdfRenderer.Page.renderRegion(bitmap: Bitmap, w: Int, h: Int, x: Int = 0, y: Int = 0) {
    require(width > 0 && height > 0)
    bitmap.eraseColor(Color.WHITE)
    val transform = Matrix().apply {
        setScale(w.toFloat() / width, h.toFloat() / height)
        postTranslate(-x.toFloat(), -y.toFloat())
    }
    render(bitmap, null, transform, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
}

class PdfTiles(private val file: File) : Closeable {
    private val lock = Mutex()
    private var renderer: PdfRenderer? = null
    @Volatile private var closed = false
    private val budget = min(48 * MB, Runtime.getRuntime().maxMemory() / 6)
    private val previewBytes = budget / 3
    private val detailBytes = budget - previewBytes
    private val previewSide = min(1536, sqrt(previewBytes / 5.0 / 4).toInt())
    private fun cache(bytes: Long) = ByteLru<PdfTileKey, Bitmap>(bytes) { it.allocationByteCount.toLong() }
    private val previews = cache(previewBytes)
    private val detail = cache(detailBytes)
    private val thumbs = cache(min(4 * MB, budget / 8))
    private val cleanup = CoroutineScope(Dispatchers.IO + SupervisorJob())

    fun keys(page: Int, w: Float, h: Float, visible: Bounds, scale: Float, visibleCount: Int) =
        tiles(page, w, h, visible, scale, previewSide, (detailBytes / MB).toInt() / visibleCount.coerceAtLeast(1))

    private fun cache(key: PdfTileKey) = if (key.preview) previews else detail
    fun peek(key: PdfTileKey) = cache(key).get(key)

    private suspend fun render(key: PdfTileKey, target: ByteLru<PdfTileKey, Bitmap>): Bitmap =
        lock.withLock {
            currentCoroutineContext().ensureActive()
            check(!closed)
            target.get(key)?.let { return@withLock it }
            val pdf = renderer ?: openRenderer(file).also { renderer = it }
            val image = pdf.openPage(key.page).use { page ->
                Bitmap.createBitmap(key.width, key.height, Bitmap.Config.ARGB_8888).also {
                    page.renderRegion(it, key.fullWidth, key.fullHeight, key.x, key.y)
                }
            }
            // Keep completed work for a following request even if its observer was replaced.
            if (!closed) target.put(key, image)
            image
        }

    suspend fun load(keys: List<PdfTileKey>, invalidate: () -> Unit) = withContext(Dispatchers.IO) {
        var notified = false
        for (key in keys.sortedByDescending { it.preview }) {
            ensureActive()
            if (peek(key) == null) {
                render(key, cache(key))
                ensureActive()
                invalidate()
                notified = true
            }
        }
        // A cancelled predecessor may have filled the cache after the current frame
        // was submitted. Its invalidation is intentionally ignored by the view.
        if (!notified && keys.isNotEmpty()) invalidate()
    }

    suspend fun thumbnail(index: Int, width: Int, height: Int): Bitmap {
        require(width in 1..320 && height in 1..320)
        return render(PdfTileKey(index, width, height, 0, 0, true), thumbs)
    }

    // No recycle on eviction: an in-flight graphics callback may still hold the image.
    override fun close() {
        closed = true
        cleanup.launch {
            try {
                lock.withLock {
                    previews.clear()
                    detail.clear()
                    thumbs.clear()
                    renderer?.close()
                    renderer = null
                }
            } finally { cleanup.cancel() }
        }
    }

    companion object {
        suspend fun validate(file: File, count: Int) {
            openRenderer(file).use { pdf ->
                require(pdf.pageCount == count)
                for (index in 0 until count) {
                    currentCoroutineContext().ensureActive()
                    pdf.openPage(index).use { require(it.width > 0 && it.height > 0) }
                }
            }
        }
    }
}
