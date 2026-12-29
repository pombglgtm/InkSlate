package com.inkslate.pdf

import android.graphics.*
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.*

/** Crop in renderer coordinates without allocating a bitmap for the entire page. */
fun capturePdf(file: File,index: Int,region: com.inkslate.canvas.Bounds): Bitmap {
    require(region.l >= 0 && region.t >= 0 && region.r <= 1 && region.b <= 1 && region.l < region.r && region.t < region.b)
    return openRenderer(file).use { renderer ->
        require(index in 0 until renderer.pageCount)
        renderer.openPage(index).use { page ->
            val w = page.width*(region.r-region.l)
            val h = page.height*(region.b-region.t)
            val scale = min(2048f/max(w,h),12f)
            val bitmap = Bitmap.createBitmap(max(1,(w*scale).roundToInt()),max(1,(h*scale).roundToInt()),Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.WHITE)
            page.render(bitmap,Rect(0,0,bitmap.width,bitmap.height),Matrix().apply {
                setScale(scale,scale)
                postTranslate(-page.width*region.l*scale,-page.height*region.t*scale)
            },PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            bitmap
        }
    }
}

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

/** Identity only. No references to a View, Activity or its lifecycle. */
class PdfWindow(val dock: Boolean = false)

/** One renderer, queue and cache set per open document. The UI never waits for PDFium. */
class PdfTiles(private val file: File, val memory: PdfMemory) : Closeable {
    private val queue = PdfRenderQueue()
    private var renderer: PdfRenderer? = null
    @Volatile private var closed = false
    private var quality = PdfQuality.HIGH
    private var generation = 0L
    private var pressure = 0
    private val single = PdfWindow()
    private val windows = mutableMapOf<PdfWindow,Set<PdfRasterKey>>()
    private var wanted: Set<PdfRasterKey> = emptySet()
    private fun cache(bytes: Long) = ByteLru<PdfRasterKey, Bitmap>(max(1, bytes)) { it.allocationByteCount.toLong() }
    private val previews = cache(memory.previews)
    private val detail = cache(memory.detail)
    private val thumbs = cache(memory.thumbnails)
    private val cleanup = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Synchronized fun setQuality(value: PdfQuality) {
        if (closed || quality == value) return
        quality = value
        generation++
        pressure = 0
        resetWindows()
        detail.clear()
    }

    /** One standard-density retry, then preview only. Never spin on a failing allocation. */
    @Synchronized fun reduceMemory(): Boolean {
        if (closed || pressure >= 2) return false
        pressure++
        generation++
        resetWindows()
        previews.clear()
        detail.clear()
        thumbs.clear()
        return true
    }

    private fun resetWindows() {
        windows.clear()
        wanted = emptySet()
    }

    @Synchronized fun release(owner: PdfWindow) {
        if (windows.remove(owner) != null) wanted = windows.values.flatten().toSet()
    }

    @Synchronized fun plan(pages: List<PdfViewport>, width: Int, height: Int,
                           owner: PdfWindow = single, split: Boolean = false): List<PdfRasterKey> {
        if (closed) return emptyList()
        val thirds = when { owner.dock -> 1; split -> 2; else -> 3 }
        val keys = memory.plan(pages, width, height, quality, generation, pressure, thirds)
        windows[owner] = keys.toSet()
        wanted = if (windows.size == 1) windows.getValue(owner) else windows.values.flatten().toSet()
        // Touch retained visible entries before inserting anything. A stale neighbour is
        // always evicted before a main-page hit, even when only part of a plan is new.
        wanted.forEach { cache(it).get(it) }
        return keys
    }

    private fun cache(key: PdfRasterKey) = if (key.preview) previews else detail
    // A retired draw must not promote off-screen entries ahead of the latest visible set.
    @Synchronized fun peek(key: PdfRasterKey) = if (key in wanted) cache(key).get(key) else null

    /** On smaller heaps a neighbour entering the window can change the preview dimensions.
     * Reuse only the same page for drawing during the transition, never as a load hit. */
    @Synchronized fun drawable(key: PdfRasterKey): Pair<PdfRasterKey, Bitmap>? {
        if (key !in wanted) return null
        cache(key).get(key)?.let { return key to it }
        return if (key.preview) previews.find { it.page == key.page } else null
    }

    /** Called under the page queue's mutex. Keep one page open for a group of visible blocks. */
    private fun openPage(index: Int): PdfRenderer.Page {
        val pdf = renderer ?: openRenderer(file).also { renderer = it }
        require(index < pdf.pageCount)
        return pdf.openPage(index)
    }

    private suspend fun render(page: PdfRenderer.Page, key: PdfRasterKey,
                               target: ByteLru<PdfRasterKey, Bitmap>): Bitmap? {
        val job = currentCoroutineContext()
        job.ensureActive()
        synchronized(this) {
            if (closed || (target !== thumbs && key !in wanted)) return null
            target.get(key)?.let { return it }
        }
        require(key.bytes <= memory.inFlight)
        val image = Bitmap.createBitmap(key.width, key.height, Bitmap.Config.ARGB_8888).also { bitmap ->
            when (key) {
                is PdfTileKey -> page.renderRegion(bitmap, key.fullWidth, key.fullHeight, key.x, key.y)
                is PdfPatch -> {
                    val projection = key.projection(page.width, page.height)
                    val transform = Matrix().apply {
                        setScale(projection.sx, projection.sy)
                        postTranslate(projection.dx, projection.dy)
                    }
                    bitmap.eraseColor(Color.WHITE)
                    page.render(bitmap, Rect(0, 0, key.width, key.height), transform,
                        PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                }
            }
        }
        synchronized(this) {
            // A running native draw can outlive cancellation. Only an identical, still
            // visible page preview can be reused by another pan during the same draw.
            if (closed || (target !== thumbs && key !in wanted) ||
                (!job.isActive && target !== previews)) return null
            target.put(key, image)
        }
        return image
    }

    suspend fun load(keys: List<PdfRasterKey>, invalidate: () -> Unit) {
        currentCoroutineContext().ensureActive()
        if (keys.isEmpty() || closed) return
        // Pans normally hit the same previews. Avoid an IO dispatch on every input sample.
        if (keys.all { peek(it) != null }) return invalidate()
        queue.foreground {
            withContext(Dispatchers.IO) {
                var notified = false
                for ((index, group) in keys.groupBy { it.page }) {
                    ensureActive()
                    if (closed) return@withContext
                    queue.page(thumbnail = false) {
                        val missing = synchronized(this@PdfTiles) {
                            group.filter { it in wanted && cache(it).get(it) == null }
                        }
                        if (missing.isEmpty()) return@page
                        openPage(index).use { page ->
                            for (key in missing) {
                                if (render(page, key, cache(key)) != null) {
                                    ensureActive()
                                    invalidate()
                                    notified = true
                                }
                            }
                        }
                    }
                }
                if (!notified && !closed && keys.any { peek(it) != null }) invalidate()
            }
        }
    }

    suspend fun thumbnail(index: Int, width: Int, height: Int): Bitmap {
        require(width in 1..320 && height in 1..320)
        val key = PdfTileKey(index, width, height, 0, 0, true)
        return withContext(Dispatchers.IO) {
            queue.page(thumbnail = true) {
                check(!closed)
                thumbs.get(key) ?: openPage(index).use {
                    val result = render(it,key,thumbs)
                    currentCoroutineContext().ensureActive()
                    checkNotNull(result)
                }
            }
        }
    }

    // Never recycle an evicted image. A submitted hardware frame may still reference it.
    @Synchronized override fun close() {
        if (closed) return
        closed = true
        resetWindows()
        previews.clear()
        detail.clear()
        thumbs.clear()
        cleanup.launch {
            try {
                queue.page(thumbnail = false) {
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
