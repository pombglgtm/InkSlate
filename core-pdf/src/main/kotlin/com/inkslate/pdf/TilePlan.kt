package com.inkslate.pdf

import com.inkslate.canvas.Bounds
import kotlin.math.*

internal const val TILE = 512
internal const val MB = 1024L * 1024
internal const val MAX_RENDER_SIDE = 32768
internal const val MAX_PREVIEW_SIDE = 2048

sealed interface PdfRasterKey {
    val page: Int
    val width: Int
    val height: Int
    val preview: Boolean
}

/** Full-page previews, thumbnails and the bounded fallback for exceptional viewports. */
data class PdfTileKey(
    override val page: Int, val fullWidth: Int, val fullHeight: Int,
    val x: Int, val y: Int, override val preview: Boolean,
    val generation: Long = 0
) : PdfRasterKey {
    init {
        require(page >= 0 && fullWidth in 1..MAX_RENDER_SIDE && fullHeight in 1..MAX_RENDER_SIDE)
        require(x in 0 until fullWidth && y in 0 until fullHeight)
        if (preview) require(x == 0 && y == 0 && max(fullWidth, fullHeight) <= MAX_PREVIEW_SIDE)
    }
    override val width get() = if (preview) fullWidth else min(TILE, fullWidth - x)
    override val height get() = if (preview) fullHeight else min(TILE, fullHeight - y)
}

internal fun tiles(
    page: Int, w: Float, h: Float, viewport: Bounds, scale: Float, previewSide: Int, maxTiles: Int,
    dock: Boolean = false, includePreview: Boolean = true
): List<PdfTileKey> {
    require(page >= 0 && w in 1f..100000f && h in 1f..100000f && scale in .01f..(if (dock) 48f else 16f))
    require(previewSide in 1..MAX_PREVIEW_SIDE && maxTiles in 0..64)
    val l = max(0f, viewport.l)
    val t = max(0f, viewport.t)
    val r = min(w, viewport.r)
    val b = min(h, viewport.b)
    if (l >= r || t >= b) return emptyList()
    fun dimension(size: Float, factor: Float, limit: Int = MAX_RENDER_SIDE) =
        ceil(size * factor).toInt().coerceIn(1, limit)
    val fit = min(16f, previewSide / max(w, h))
    val preview = if (includePreview) PdfTileKey(page, dimension(w, fit, previewSide),
        dimension(h, fit, previewSide), 0, 0, true) else null
    // Quantize to half octaves. Reduce resolution under pressure rather than evict
    // part of the current viewport in an endless repaint loop.
    // Bound the virtual page and translation too, even for a 512px destination bitmap.
    var level = min(MAX_RENDER_SIDE / max(w, h), 2.0.pow(ceil(log2(scale.toDouble()) * 2) / 2).toFloat())
    while (level > fit * 1.08f && maxTiles > 0) {
        val width = dimension(w, level)
        val height = dimension(h, level)
        fun span(a: Float, z: Float, extent: Float, pixels: Int): IntRange {
            val factor = pixels.toDouble() / extent / TILE
            return floor(a * factor).toInt() until min(ceil(z * factor).toInt(), (pixels + TILE - 1) / TILE)
        }
        val xs = span(l, r, w, width)
        val ys = span(t, b, h, height)
        if (xs.count().toLong() * ys.count() <= maxTiles) return buildList {
            if (preview != null) add(preview)
            for (y in ys) for (x in xs) add(PdfTileKey(page, width, height, x*TILE, y*TILE, false))
        }
        level *= .70710677f
    }
    return listOfNotNull(preview)
}

internal class ByteLru<K, V : Any>(private val capacity: Long, private val bytes: (V) -> Long) {
    private val entries = LinkedHashMap<K, V>(16, .75f, true)
    var used = 0L
        private set
    init { require(capacity > 0) }

    @Synchronized fun get(key: K): V? = entries[key]

    // A temporary substitute must not promote an old entry past the current visible set.
    @Synchronized fun find(matches: (K) -> Boolean): Pair<K, V>? =
        entries.entries.firstOrNull { matches(it.key) }?.toPair()

    @Synchronized fun put(key: K, value: V) {
        val size = bytes(value)
        if (size !in 1..capacity) return
        entries.remove(key)?.let { used -= bytes(it) }
        val oldest = entries.values.iterator()
        while (used > capacity - size) {
            used -= bytes(oldest.next())
            oldest.remove()
        }
        entries[key] = value
        used += size
    }

    @Synchronized fun clear() {
        entries.clear()
        used = 0
    }
}
