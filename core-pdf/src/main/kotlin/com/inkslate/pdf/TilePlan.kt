package com.inkslate.pdf

import com.inkslate.canvas.Bounds
import kotlin.math.*

internal const val TILE = 512
internal const val APRON = 2
internal const val MB = 1024L * 1024
internal const val MAX_RENDER_SIDE = 32768
internal const val MAX_PREVIEW_SIDE = 2048
private const val GRID_LIMIT = MAX_RENDER_SIDE - 2 * APRON
// One fixed scale in pixels per PDF point. At 1.16 the half-octave levels
// retain the tablet's reading densities within the split and single-pane caps.
private const val BASE = 1.16

/** x and y are the first owned page pixels. Padding is sampled, never owned. */
data class PdfTileKey(
    val page: Int, val fullWidth: Int, val fullHeight: Int,
    val x: Int, val y: Int, val preview: Boolean,
    val generation: Long = 0
) {
    init {
        require(page >= 0 && x in 0 until fullWidth && y in 0 until fullHeight)
        if (preview) require(x == 0 && y == 0 && max(fullWidth,fullHeight) <= MAX_PREVIEW_SIDE)
        else require(x % TILE == 0 && y % TILE == 0 && max(fullWidth,fullHeight) <= GRID_LIMIT)
    }

    val contentWidth = if (preview) fullWidth else min(TILE,fullWidth-x)
    val contentHeight = if (preview) fullHeight else min(TILE,fullHeight-y)
    val padLeft = min(APRON,x)
    val padTop = min(APRON,y)
    val width = contentWidth + padLeft + min(APRON,fullWidth-x-contentWidth)
    val height = contentHeight + padTop + min(APRON,fullHeight-y-contentHeight)
    val bytes get() = 4L * width * height
    internal val pixels get() = fullWidth.toLong()*fullHeight

    /** Compare owned (not padded) regions across different page levels. Products
     * fit in an Int because both axes are capped below 32768 pixels. */
    internal fun overlaps(other: PdfTileKey) = page == other.page && generation == other.generation &&
        x*other.fullWidth < (other.x+other.contentWidth)*fullWidth &&
        other.x*fullWidth < (x+contentWidth)*other.fullWidth &&
        y*other.fullHeight < (other.y+other.contentHeight)*fullHeight &&
        other.y*fullHeight < (y+contentHeight)*other.fullHeight

    // Each shared edge is evaluated once from the same absolute page coordinate.
    fun destination(view: PdfViewport): Bounds {
        val tr = view.transform
        fun edge(start: Float, length: Float, pixel: Int, pixels: Int) =
            (start + length.toDouble()*tr.scale*pixel/pixels).toFloat()
        return Bounds(edge(tr.offset.x,view.width,x,fullWidth),edge(tr.offset.y,view.height,y,fullHeight),
            edge(tr.offset.x,view.width,x+contentWidth,fullWidth),
            edge(tr.offset.y,view.height,y+contentHeight,fullHeight))
    }
}

/** A half-open rectangular selection of a fixed page level, in tile indices. */
internal class TileGrid(
    private val page: Int, private val generation: Long, val exponent: Int,
    private val w: Int, private val h: Int, private val xs: IntRange, private val ys: IntRange
) {
    private fun span(axis: IntRange, pixels: Int): Long {
        if (axis.isEmpty()) return 0
        val start = axis.first*TILE
        val end = min(pixels,(axis.last+1)*TILE)
        // The last strip can be a single pixel. Count actual neighbours on each side.
        val inner = (axis.count()-1)*2*APRON
        val lastPad = if (axis.count()>1) min(0,pixels-axis.last*TILE-APRON) else 0
        return (end-start + inner + lastPad + min(APRON,start) + min(APRON,pixels-end)).toLong()
    }
    val bytes = 4 * span(xs,w) * span(ys,h)
    val count = xs.count() * ys.count()
    private fun key(x: Int,y: Int) = PdfTileKey(page,w,h,x*TILE,y*TILE,false,generation)
    fun visible() = buildList {
        for (y in ys) for (x in xs) add(key(x,y))
    }

    fun ring() = buildList {
        if (xs.isEmpty() || ys.isEmpty()) return@buildList
        for (y in max(0,ys.first-1)..min((h-1)/TILE,ys.last+1))
            for (x in max(0,xs.first-1)..min((w-1)/TILE,xs.last+1))
                if (x !in xs || y !in ys) add(key(x,y))
    }
}

/** Cost a whole level before allocating any keys. A huge virtual page must never
 * produce an unbounded list or a partially resident target. */
internal fun PdfViewport.grid(windowWidth: Int, windowHeight: Int, quality: PdfQuality,
                              generation: Long, budget: Long, inFlight: Long,
                              ceiling: Int = Int.MAX_VALUE): TileGrid? {
    if (budget < 4 || inFlight < 4 || windowWidth <= 0 || windowHeight <= 0) return null
    val origin = transform.offset
    val sw = width.toDouble() * transform.scale
    val sh = height.toDouble() * transform.scale
    if (origin.x >= windowWidth || origin.y >= windowHeight || origin.x+sw <= 0 || origin.y+sh <= 0) return null
    fun range(start: Float, screen: Int, length: Double, pixels: Int): IntRange {
        val step = pixels / length / TILE
        val first = floor(-start*step).toInt().coerceAtLeast(0)
        val end = ceil((screen.toDouble()-start)*step).toInt().coerceAtMost((pixels+TILE-1)/TILE)
        return first until end
    }
    val request = transform.scale.toDouble()*quality.density
    var exponent = min(ceiling,ceil(log2(request / BASE)*2).toInt())
    val cap = GRID_LIMIT / max(width,height).toDouble()
    exponent = min(exponent,ceil(log2(cap / BASE)*2).toInt())
    // Oversized virtual pages may have tiny final strips. Also bound the number
    // of native calls for a matrix-limited coarse fallback, independent of bytes.
    val maxCount = if (request > cap) (budget/MB).coerceIn(1,64) else Long.MAX_VALUE
    while (true) {
        val level = min(cap,BASE * 2.0.pow(exponent/2.0))
        val w = ceil(width*level).toInt().coerceIn(1,GRID_LIMIT)
        val h = ceil(height*level).toInt().coerceIn(1,GRID_LIMIT)
        val grid = TileGrid(page,generation,exponent,w,h,range(origin.x,windowWidth,sw,w),range(origin.y,windowHeight,sh,h))
        if (grid.bytes == 0L) return null
        if (grid.count <= maxCount && grid.bytes <= budget &&
            4L*min(w,TILE+2*APRON)*min(h,TILE+2*APRON) <= inFlight) return grid
        if (w <= TILE && h <= TILE) return null
        exponent--
    }
}

internal class ByteLru<K, V : Any>(private val capacity: Long, private val bytes: (V) -> Long) {
    private val entries = LinkedHashMap<K, V>(16, .75f, true)
    var used = 0L
        private set
    init { require(capacity > 0) }

    @Synchronized fun get(key: K): V? = entries[key]

    // A temporary substitute must not promote an old entry past the current visible set.
    @Synchronized fun find(matches: (K) -> Boolean): Pair<K, V>? =
        entries.entries.lastOrNull { matches(it.key) }?.toPair()

    @Synchronized fun matching(matches: (K) -> Boolean): List<Pair<K,V>> =
        entries.entries.mapNotNull { if (matches(it.key)) it.toPair() else null }

    /** Membership must not change access order while selecting an eviction victim. */
    @Synchronized operator fun contains(key: K) = entries.containsKey(key)

    @Synchronized fun put(key: K, value: V, pinned: Set<K> = emptySet(),
                          prefer: ((K) -> Boolean)? = null): Boolean {
        val size = bytes(value)
        if (size !in 1..capacity) return false
        entries.remove(key)?.let { used -= bytes(it) }
        if (used > capacity-size) {
            fun evict(keep: ((K) -> Boolean)?) {
                val oldest = entries.entries.iterator()
                while (used > capacity-size && oldest.hasNext()) {
                    val entry = oldest.next()
                    if (entry.key in pinned || keep?.invoke(entry.key)==true) continue
                    used -= bytes(entry.value)
                    oldest.remove()
                }
            }
            evict(prefer)
            // The target set is mandatory. Only transition pixels can yield
            // when an old and new level cannot both fit in the remaining space.
            if (used > capacity-size && prefer!=null) evict(null)
            if (used > capacity-size) return false
        }
        entries[key] = value
        used += size
        return true
    }

    @Synchronized fun clear() {
        entries.clear()
        used = 0
    }
}
