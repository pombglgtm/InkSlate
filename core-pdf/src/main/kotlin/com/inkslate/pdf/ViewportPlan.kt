package com.inkslate.pdf

import com.inkslate.canvas.Bounds
import com.inkslate.canvas.Vec2
import com.inkslate.canvas.ViewportTransform
import kotlin.math.*

enum class PdfQuality(val density: Float) { STANDARD(1f), HIGH(1.5f), ULTRA(2f) }

private const val CROP_SIDE = 640
private const val APRON = 2
private const val ULTRA_SIDE = (CROP_SIDE + 2 * APRON) * 2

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
    private val margin = if (quality == PdfQuality.STANDARD) 0 else APRON
    private fun pad(span: Int) = if (quality == PdfQuality.HIGH) span and 1 else 0
    val destination = Pixels(clip.left - margin, clip.top - margin,
        clip.right + margin + pad(clip.width), clip.bottom + margin + pad(clip.height))
    override val width = (destination.width * quality.density).toInt()
    override val height = (destination.height * quality.density).toInt()

    init {
        require(clip.left >= 0 && clip.top >= 0 && clip.right <= MAX_RENDER_SIDE && clip.bottom <= MAX_RENDER_SIDE)
        require(clip.width in 1..CROP_SIDE && clip.height in 1..CROP_SIDE)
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
    // Keep the M2 detail budget byte-for-byte, including rounding at a density
    // boundary on a half-size split heap. A 640px crop + two 2px aprons at 2x
    // is the largest possible allocation. Capping the reserve there cannot
    // change the subdivision, projection, or number of available detail bytes.
    private val working = (limit - limit / 16) / 2 - min(4 * MB, limit / 32)
    val detail = min(80 * MB, working - working / 5)
    val inFlight = min(limit / 16, 4L * ULTRA_SIDE * ULTRA_SIDE)
    val thumbnails = min(limit / 32, if (limit < 160 * MB) MB else 2 * MB)
    val previews = min(30 * MB, (limit - inFlight) / 2 - thumbnails - detail)
    internal val previewSlots = when {
        previews >= 30 * MB -> 10
        previews >= 20 * MB -> 8
        limit >= 96 * MB -> 7
        else -> 5
    }

    private fun dimension(side: Int, size: Float, longest: Float) =
        ceil(size * min(16.0, side / longest.toDouble())).toInt().coerceIn(1, side)

    private fun fit(width: Float, height: Float, bytes: Long, ceiling: Int): Int {
        val longest = max(width, height)
        var low = 1
        var high = min(ceiling, ceil(longest * 16f).toInt())
        while (low < high) {
            val mid = (low + high + 1) / 2
            val area = dimension(mid, width, longest).toLong() * dimension(mid, height, longest)
            if (area * 4 <= bytes) low = mid else high = mid - 1
        }
        return low
    }

    /** Same key for every role, including an off-screen neighbour with no viewport. */
    internal fun preview(page: Int, width: Float, height: Float, pressure: Int): PdfTileKey? {
        require(page >= 0 && width in 1f..100000f && height in 1f..100000f)
        val bytes = min(inFlight, previews / previewSlots)
        if (bytes < 4) return null
        val longest = max(width, height)
        val side = max(1, fit(width, height, bytes, 1024) shr pressure.coerceIn(0, 2))
        return PdfTileKey(page, dimension(side, width, longest), dimension(side, height, longest), 0, 0, true)
    }

    /** M2 used the remaining per-sheet share as the cutoff for the coarse pyramid.
     * Preserve that detail reservation only when another sheet follows an oversized
     * crop. Otherwise an early sheet can absorb bytes needed for a thin trailing edge.
     * This is a numeric cutoff only: never create, load or cache a preview from it. */
    private fun coarseCutoff(visible: List<Pair<PdfViewport, Pixels>>, index: Int, thirds: Int): Int {
        var left = (working - detail) * thirds / 3
        val reserve = min(4 * MB, left / (2 * visible.size))
        for (i in 0..index) {
            val page = visible[i].first
            val share = min(limit / 16, left - reserve * (visible.lastIndex - i))
            val side = fit(page.width, page.height, share, MAX_PREVIEW_SIDE)
            if (i == index) return side
            val longest = max(page.width, page.height)
            left -= 4L * dimension(side, page.width, longest) * dimension(side, page.height, longest)
        }
        error("No such sheet")
    }

    private fun patches(view: PdfViewport, visible: Pixels, quality: PdfQuality, bytes: Long,
                        generation: Long): List<PdfPatch>? {
        if (visible.right > MAX_RENDER_SIDE || visible.bottom > MAX_RENDER_SIDE) return null
        if (max(view.width, view.height) * view.transform.scale * quality.density > MAX_RENDER_SIDE - 8) return null
        val side = min(CROP_SIDE, (sqrt(inFlight / 4.0) / quality.density).toInt() - 2 * APRON) / 2 * 2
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
        val coarse = mutableListOf<Pair<PdfViewport, PdfTileKey>>()
        var available = detail * thirds / 3
        var held = 0L
        fun fallback(view: PdfViewport, cutoff: Int): List<PdfTileKey> {
            val tr = view.transform
            val crop = Bounds.of(listOf(tr.world(Vec2(0f, 0f)), tr.world(Vec2(width.toFloat(), height.toFloat()))))
            return tiles(view.page, view.width, view.height, crop, tr.scale, cutoff,
                min(64L, available / MB).toInt(), dock = thirds == 1, includePreview = false)
        }
        for ((i, item) in visible.withIndex()) {
            val (view, rect) = item
            val base = preview(view.page, view.width, view.height, pressure) ?: continue
            result.add(base)
            if (pressure >= 2) continue
            val best = if (pressure == 0) quality else PdfQuality.STANDARD
            val exact = (best.ordinal downTo 0).firstNotNullOfOrNull { level ->
                patches(view, rect, PdfQuality.entries[level], available, generation)
            }
            if (exact != null) {
                result.addAll(exact)
                available -= exact.sumOf { it.bytes }
            } else if (pressure == 0 && available >= MB && inFlight >= MB) {
                coarse += view to base
                if (i < visible.lastIndex) {
                    val cost = fallback(view, coarseCutoff(visible, i, thirds)).sumOf { it.bytes }
                    held += cost
                    available -= cost
                }
            }
        }
        // Exact densities are now fixed. Use the actual whole-page resolution to
        // avoid drawing a coarser block over a sharper cached preview.
        available += held
        for ((view, base) in coarse) {
            if (available < MB) break
            for (key in fallback(view, max(base.width, base.height))) {
                result.add(key.copy(generation = generation))
                available -= key.bytes
            }
        }
        return result
    }
}

val PdfRasterKey.bytes: Long get() = width.toLong() * height * 4
