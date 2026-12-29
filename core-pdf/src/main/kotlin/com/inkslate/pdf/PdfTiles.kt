package com.inkslate.pdf

import android.graphics.*
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.inkslate.canvas.Bounds
import java.io.Closeable
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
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

internal data class RenderArea(val clip: Rect, val matrix: Matrix)

internal fun renderArea(bitmap: Bitmap, width: Int, height: Int, w: Int, h: Int, x: Int, y: Int): RenderArea {
    require(w in 1..MAX_RENDER_SIDE && h in 1..MAX_RENDER_SIDE && x in 0 until w && y in 0 until h)
    require(!bitmap.isRecycled && bitmap.isMutable && bitmap.config == Bitmap.Config.ARGB_8888)
    require(bitmap.width in 1..MAX_PREVIEW_SIDE && bitmap.height in 1..MAX_PREVIEW_SIDE)
    require(width > 0 && height > 0)
    val sx = w.toFloat() / width
    val sy = h.toFloat() / height
    require(sx.isFinite() && sy.isFinite() && sx > 0f && sy > 0f)
    val clip = Rect(0, 0, min(bitmap.width, w - x), min(bitmap.height, h - y))
    val transform = Matrix().apply {
        setScale(sx, sy)
        postTranslate(-x.toFloat(), -y.toFloat())
    }
    return RenderArea(clip, transform)
}

internal fun PdfRenderer.Page.renderRegion(bitmap: Bitmap, w: Int, h: Int, x: Int = 0, y: Int = 0) {
    val area = renderArea(bitmap, width, height, w, h, x, y)
    bitmap.eraseColor(Color.WHITE)
    render(bitmap, area.clip, area.matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
}

/** A native page already rendering cannot be preempted. Recheck priority *after* taking
 * the mutex so older queued thumbnails cannot delay a newly visible page. */
internal class PdfRenderQueue {
    private val lock = Mutex()
    private val visible = MutableStateFlow(0)

    suspend fun <T> foreground(block: suspend () -> T): T {
        visible.update { it + 1 }
        try { return block() }
        finally { visible.update { it - 1 } }
    }

    suspend fun <T> page(thumbnail: Boolean, draw: suspend () -> T): T {
        while (true) {
            if (thumbnail) visible.first { it == 0 }
            lock.withLock {
                currentCoroutineContext().ensureActive()
                if (!thumbnail || visible.value == 0) return draw()
            }
        }
    }
}

class PdfTiles(private val file: File) : Closeable {
    private val queue = PdfRenderQueue()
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
        queue.page(thumbnail = target === thumbs) {
            check(!closed)
            target.get(key)?.let { return@page it }
            val pdf = renderer ?: openRenderer(file).also { renderer = it }
            require(key.page < pdf.pageCount)
            val image = pdf.openPage(key.page).use { page ->
                currentCoroutineContext().ensureActive()
                Bitmap.createBitmap(key.width, key.height, Bitmap.Config.ARGB_8888).also {
                    page.renderRegion(it, key.fullWidth, key.fullHeight, key.x, key.y)
                }
            }
            // Keep completed work for a following request even if its observer was replaced.
            if (!closed) target.put(key, image)
            image
        }

    suspend fun load(keys: List<PdfTileKey>, invalidate: () -> Unit) = queue.foreground {
        withContext(Dispatchers.IO) {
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
            // A cancelled predecessor may have filled the cache after submission.
            if (!notified && keys.isNotEmpty()) invalidate()
        }
    }

    suspend fun thumbnail(index: Int, width: Int, height: Int): Bitmap {
        require(width in 1..320 && height in 1..320)
        return withContext(Dispatchers.IO) {
            render(PdfTileKey(index, width, height, 0, 0, true), thumbs)
        }
    }

    // No recycle on eviction: an in-flight graphics callback may still hold the image.
    @Synchronized override fun close() {
        if (closed) return
        closed = true
        cleanup.launch {
            try {
                queue.page(thumbnail = false) {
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
