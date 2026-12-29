package com.inkslate.pdf

import com.inkslate.canvas.Bounds
import com.inkslate.canvas.Vec2
import com.inkslate.canvas.ViewportTransform
import kotlin.math.*

enum class PdfQuality(val density: Float) { STANDARD(1f), HIGH(1.5f), ULTRA(2f) }

data class PdfViewport(val page: Int, val width: Float, val height: Float, val transform: ViewportTransform) {
    init {
        require(page >= 0 && width in 1f..100000f && height in 1f..100000f)
    }

    internal fun clip(w: Int, h: Int): Pixels? {
        val origin = transform.offset
        val end = transform.screen(Vec2(width, height))
        val left = floor(origin.x).toInt().coerceAtLeast(0)
        val top = floor(origin.y).toInt().coerceAtLeast(0)
        val right = ceil(end.x).toInt().coerceAtMost(w)
        val bottom = ceil(end.y).toInt().coerceAtMost(h)
        if (left >= right || top >= bottom) return null
        return Pixels(left, top, right, bottom)
    }
}

/** Half-open physical pixel bounds in the unscaled drawing surface. */
data class Pixels(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top
}

data class PdfProjection(val sx: Float, val sy: Float, val dx: Float, val dy: Float)

/** The clip owns each screen pixel once. Draw the entire bitmap to destination, then clip.
 * A two-pixel apron supplies filter taps. Pad odd 3:2 spans instead of stretching a rounded bitmap. */
@ConsistentCopyVisibility
data class PdfPatch internal constructor(
    val view: PdfViewport, val clip: Pixels, val quality: PdfQuality, val generation: Long
) : PdfRasterKey {
    override val page get() = view.page
    override val preview get() = false
    private val margin = if (quality == PdfQuality.STANDARD) 0 else 2
    private fun pad(span: Int) = if (quality == PdfQuality.HIGH) span and 1 else 0
    val destination = Pixels(clip.left - margin, clip.top - margin,
        clip.right + margin + pad(clip.width), clip.bottom + margin + pad(clip.height))
    override val width = (destination.width * quality.density).toInt()
    override val height = (destination.height * quality.density).toInt()

    init {
        require(clip.left >= 0 && clip.top >= 0 && clip.right <= MAX_RENDER_SIDE && clip.bottom <= MAX_RENDER_SIDE)
        require(clip.width in 1..640 && clip.height in 1..640)
        require(width in 1..MAX_PREVIEW_SIDE && height in 1..MAX_PREVIEW_SIDE)
    }

    // Android exposes integer pt page dimensions. Account for the imported fractional crop box.
    fun projection(pageWidth: Int, pageHeight: Int): PdfProjection {
        require(pageWidth > 0 && pageHeight > 0)
        val tr = view.transform
        val d = quality.density
        val sx = view.width / pageWidth * tr.scale * d
        val sy = view.height / pageHeight * tr.scale * d
        val dx = (tr.offset.x - destination.left) * d
        val dy = (tr.offset.y - destination.top) * d
        require(sx > 0 && sy > 0 && sx * pageWidth <= MAX_RENDER_SIDE && sy * pageHeight <= MAX_RENDER_SIDE)
        require(abs(dx) <= MAX_RENDER_SIDE && abs(dy) <= MAX_RENDER_SIDE)
        return PdfProjection(sx, sy, dx, dy)
    }
}

/** Budget includes a second cache's worth of old frame references and one serialized allocation. */
class PdfMemory(memoryClassMb: Int, maxMemory: Long = Runtime.getRuntime().maxMemory()) {
    val limit = min(256 * MB, min(memoryClassMb.toLong() * MB, maxMemory).coerceAtLeast(0) / 2)
    val inFlight = limit / 16
    val thumbnails = min(4 * MB, limit / 32)
    private val working = (limit - inFlight) / 2 - thumbnails
    val previews = max(working / 5, working - 80 * MB)
    val detail = working - previews

    private fun preview(view: PdfViewport, bytes: Long, ceiling: Int): PdfTileKey? {
        if (bytes < 4) return null
        val longest = max(view.width, view.height)
        fun dimension(side: Int, size: Float) = ceil(size * min(16.0, side / longest.toDouble()))
            .toInt().coerceIn(1, side)
        var low = 1
        var high = ceiling
        while (low < high) {
            val mid = (low + high + 1) / 2
            if (dimension(mid, view.width).toLong() * dimension(mid, view.height) * 4 <= bytes) low = mid
            else high = mid - 1
        }
        return PdfTileKey(view.page, dimension(low, view.width), dimension(low, view.height), 0, 0, true)
    }

    private fun patches(view: PdfViewport, visible: Pixels, quality: PdfQuality, bytes: Long,
                        generation: Long): List<PdfPatch>? {
        if (visible.right > MAX_RENDER_SIDE || visible.bottom > MAX_RENDER_SIDE) return null
        if (max(view.width, view.height) * view.transform.scale * quality.density > MAX_RENDER_SIDE - 8) return null
        val side = min(640, (sqrt(inFlight / 4.0) / quality.density).toInt() - 4) / 2 * 2
        if (side < 2) return null
        val columns = (visible.width + side - 1) / side
        val rows = (visible.height + side - 1) / side
        if (columns.toLong() * rows > 64) return null
        var remaining = bytes
        val result = ArrayList<PdfPatch>(columns * rows)
        for (y in visible.top until visible.bottom step side) for (x in visible.left until visible.right step side) {
            val rect = Pixels(x, y, min(x + side, visible.right), min(y + side, visible.bottom))
            val key = PdfPatch(view, rect, quality, generation)
            if (key.bytes > inFlight || key.bytes > remaining) return null
            remaining -= key.bytes
            result.add(key)
        }
        return result
    }

    /** Input is the active page followed by its closest neighbours. Never divide by page count. */
    fun plan(pages: List<PdfViewport>, width: Int, height: Int, quality: PdfQuality,
             generation: Long = 0, pressure: Int = 0, thirds: Int = 3): List<PdfRasterKey> {
        require(thirds in 1..3)
        if (width <= 0 || height <= 0 || pages.isEmpty()) return emptyList()
        val visible = pages.take(5).mapNotNull { view -> view.clip(width, height)?.let { view to it } }
        val result = mutableListOf<PdfRasterKey>()
        var available = detail * thirds / 3
        var previewBytes = previews * thirds / 3
        val reserve = min(4 * MB, previewBytes / (2 * max(1, visible.size)))
        for ((i, item) in visible.withIndex()) {
            val (view, rect) = item
            val allowance = min(inFlight, previewBytes - reserve * (visible.lastIndex - i))
            val base = preview(view, allowance, MAX_PREVIEW_SIDE shr pressure.coerceIn(0, 2)) ?: continue
            result.add(base)
            previewBytes -= base.bytes
            if (pressure >= 2) continue
            val best = if (pressure == 0) quality else PdfQuality.STANDARD
            val exact = (best.ordinal downTo 0).firstNotNullOfOrNull { level ->
                patches(view, rect, PdfQuality.entries[level], available, generation)
            }
            if (exact != null) {
                result.addAll(exact)
                available -= exact.sumOf { it.bytes }
            } else if (pressure == 0 && available >= MB && inFlight >= MB) {
                // Very large virtual pages or very small heaps retain a bounded coarse layer.
                val tr = view.transform
                val crop = Bounds.of(listOf(tr.world(Vec2(0f, 0f)), tr.world(Vec2(width.toFloat(), height.toFloat()))))
                val fallback = tiles(view.page, view.width, view.height, crop, tr.scale,
                    max(base.width, base.height), min(64L, available / MB).toInt(), dock = thirds == 1).drop(1)
                for (key in fallback) {
                    result.add(key.copy(generation = generation))
                    available -= key.bytes
                }
            }
        }
        return result
    }
}

val PdfRasterKey.bytes: Long get() = width.toLong() * height * 4
