package com.inkslate.pdf

import com.inkslate.canvas.Vec2
import com.inkslate.canvas.ViewportTransform
import kotlin.math.*

enum class PdfQuality(val density: Float) { STANDARD(1f), HIGH(1.5f), ULTRA(2f) }

/** Additional paper never enters the raster dimensions or the pyramid keys. */
fun PlannedPage.viewport(view: ViewportTransform,screenW: Int,screenH: Int): PdfViewport? {
    val index = sourcePdfPageIndex ?: return null
    return PdfViewport(index,width,height,margins.contentTransform(view)).takeIf { it.area(screenW,screenH)>0 }
}

data class PdfViewport(val page: Int, val width: Float, val height: Float, val transform: ViewportTransform) {
    init {
        require(page >= 0 && width in 1f..100000f && height in 1f..100000f)
    }

    internal fun area(w: Int,h: Int): Double {
        val origin = transform.offset
        fun visible(start: Float, extent: Float, screen: Int) =
            (min(screen.toDouble(),start + extent.toDouble()*transform.scale)-max(0f,start)).coerceAtLeast(0.0)
        return visible(origin.x,width,w)*visible(origin.y,height,h)
    }
}

internal data class TileLayout(
    val visible: List<PdfTileKey>, val overscan: List<PdfTileKey>, val levels: Map<Int,Int> = emptyMap()
)

/** Per-document cap, already divided by the number of visible notebooks.
 * The active LRUs, one serial allocation and headroom all fit in half of the
 * smaller heap bound. Frames carry keys, not a second pinned cache of bitmaps. */
class PdfMemory(memoryClassMb: Int, maxMemory: Long = Runtime.getRuntime().maxMemory()) {
    val limit = min(256 * MB, min(memoryClassMb.toLong() * MB, maxMemory).coerceAtLeast(0) / 2)
    val detail = min(144 * MB, if (limit < 32 * MB) limit * 3/5 else limit * 25/32)
    val thumbnails = min(limit / 32, if (limit < 160 * MB) MB else 2 * MB)
    val previews = min(64 * MB,(limit-detail)*4/7)
    internal val previewSlots = when {
        limit >= 256 * MB -> 10
        limit >= 192 * MB -> 8
        limit >= 96 * MB -> 7
        else -> 5
    }
    val inFlight = min(limit/16,max(4L*(TILE+2*APRON)*(TILE+2*APRON),previews/previewSlots))
    // Allow for allocation alignment. The live cache also pins visible keys during eviction.
    internal val available = detail - detail/128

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
    internal fun preview(page: Int, width: Float, height: Float, pressure: Int, slots: Int = previewSlots): PdfTileKey? {
        require(page >= 0 && width in 1f..100000f && height in 1f..100000f)
        val bytes = min(inFlight, previews / slots)
        if (bytes < 4) return null
        val longest = max(width, height)
        val side = max(1, fit(width, height, bytes, 1536) shr pressure.coerceIn(0, 2))
        return PdfTileKey(page, dimension(side, width, longest), dimension(side, height, longest), 0, 0, true)
    }

    fun plan(pages: List<PdfViewport>, width: Int, height: Int, quality: PdfQuality,
             generation: Long = 0, pressure: Int = 0, thirds: Int = 3): List<PdfTileKey> {
        require(thirds in 1..3)
        return layout(pages,width,height,quality,generation,pressure,available*thirds/3,null).visible
    }

    /** Reserve the anchor first. Fit thin edges before spending the rest on a
     * large neighbour. Render order is independent of that allocation order. */
    internal fun layout(pages: List<PdfViewport>, width: Int, height: Int, quality: PdfQuality,
                        generation: Long, pressure: Int, budget: Long, direction: Vec2?,
                        ceilings: Map<Int,Int> = emptyMap(), slots: Int = previewSlots): TileLayout {
        if (width<=0 || height<=0 || pages.isEmpty()) return TileLayout(emptyList(),emptyList())
        val views = pages.take(5).filter { it.area(width,height)>0 }.distinctBy { it.page }
        val keys = views.mapNotNull { preview(it.page,it.width,it.height,pressure,slots) }.toMutableList()
        if (views.isEmpty() || pressure>=2 || keys.isEmpty()) return TileLayout(keys,emptyList())
        val goal = if (pressure>0) PdfQuality.STANDARD else quality
        val center = Vec2(width*.5f,height*.5f)
        val levels = mutableMapOf<Int,Int>()
        var remaining = budget
        val tiles = mutableListOf<Pair<PdfTileKey,Float>>()
        val ring = mutableListOf<Pair<PdfTileKey,Vec2>>()
        val order = listOf(views.first()) + views.drop(1).sortedBy { it.area(width,height) }
        for (view in order) {
            val grid = view.grid(width,height,goal,generation,remaining,inFlight,
                ceilings[view.page] ?: Int.MAX_VALUE) ?: continue
            levels[view.page] = grid.exponent
            remaining -= grid.bytes
            for (key in grid.visible()) {
                val v = key.destination(view).center-center
                tiles += key to (v.x*v.x+v.y*v.y)
            }
            if (direction!=null && pressure==0) {
                for (key in grid.ring()) ring += key to (key.destination(view).center-center)
            }
        }
        tiles.sortedBy { it.second }.mapTo(keys) { it.first }
        if (direction==null || ring.isEmpty()) return TileLayout(keys,emptyList(),levels)
        // Score by the cosine of the angle to the last pan, then proximity.
        val sorted = ring.sortedWith(compareByDescending<Pair<PdfTileKey,Vec2>> { (_,v) ->
            (v.x*direction.x+v.y*direction.y)/max(1f,v.length())
        }.thenBy { it.second.length() })
        val overscan = buildList {
            for ((key,_) in sorted) {
                if (key.bytes <= remaining && key.bytes <= inFlight) {
                    add(key)
                    remaining -= key.bytes
                }
            }
        }
        return TileLayout(keys,overscan,levels)
    }
}
