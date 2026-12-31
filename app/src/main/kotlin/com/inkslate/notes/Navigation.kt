package com.inkslate.notes

import com.inkslate.canvas.Vec2
import com.inkslate.canvas.ViewportTransform
import kotlin.math.*

/** Skip the page edge on both axes, including paper sizes divisible by the grid spacing. */
internal fun templateTicks(visibleStart: Float,visibleEnd: Float,extent: Float): IntRange {
    val first = (visibleStart/32).toInt().coerceAtLeast(1)
    val last = min((visibleEnd/32).toInt(),ceil(extent/32).toInt()-1)
    return first..last
}

/** Prefix heights keep mixed portrait/landscape layout independent of document length per frame. */
internal class PageStrip(val sizes: List<Vec2>) {
    private val tops = DoubleArray(sizes.size + 1).apply {
        sizes.forEachIndexed { i, size -> this[i + 1] = this[i] + size.y }
    }
    fun distance(from: Int, to: Int) = (tops[to] - tops[from]).toFloat()
}

internal fun zoomLabel(scale: Float,fit: Float): Int? {
    val ratio = scale / fit
    return if (!ratio.isFinite() || ratio in .98f..1.02f) null else (ratio*100).roundToInt()
}

/** Shared geometry for displayed pages, pointer hit testing and reflow. */
internal class PageLayout(
    val window: Vec2,
    val paper: Vec2,
    val gap: Float,
    val continuous: Boolean,
    private val last: Int,
    private val strip: PageStrip? = null
) {
    private val fitWidth = (window.x-2*gap)/paper.x
    private val fitHeight = (window.y-2*gap)/paper.y
    // The visible strip always fits the active page and at most two neighbours on each side.
    private val stripMin = window.y/(2.9f*paper.y)
    val fitScale = (if (continuous) max(fitWidth,stripMin) else min(fitWidth,fitHeight))
        .coerceIn(ViewportTransform.MIN,ViewportTransform.MAX)
    private val minScale = if (continuous) max(fitScale*.55f,stripMin)
        .coerceIn(ViewportTransform.MIN,ViewportTransform.MAX) else fitScale

    fun fit(index: Int): ViewportTransform {
        val top = (window.y - paper.y*fitScale)/2
        return constrain(index,ViewportTransform(fitScale,
            Vec2((window.x-paper.x*fitScale)/2,if (continuous) max(gap,top) else top)))
    }

    fun reflow(index: Int,oldWindow: Vec2,view: ViewportTransform): ViewportTransform {
        val oldLayout = PageLayout(oldWindow,paper,gap,continuous,last,strip)
        if (view == oldLayout.fit(index)) return fit(index)
        val focus = view.world(oldWindow*.5f)
        val scale = (view.scale*fitScale/oldLayout.fitScale).coerceIn(minScale,ViewportTransform.MAX)
        return constrain(index,ViewportTransform(scale,window*.5f - focus*scale))
    }

    fun stride(view: ViewportTransform) = view.scale*paper.y + gap

    fun centered(index: Int,view: ViewportTransform) = constrain(index,view)

    private fun distance(from: Int, to: Int, scale: Float): Float =
        (strip?.distance(from, to) ?: ((to-from) * paper.y)) * scale + (to-from) * gap

    fun relative(from: Int, to: Int, view: ViewportTransform): ViewportTransform {
        val width = strip?.sizes?.get(to)?.x ?: paper.x
        val left = view.offset.x + (paper.x - width) * view.scale / 2
        val screenWidth = width * view.scale
        val x = if (screenWidth <= window.x) (window.x - screenWidth)/2
            else left.coerceIn(window.x - screenWidth, 0f)
        return view.copy(offset = Vec2(x, view.offset.y + distance(from, to, view.scale)))
    }

    private fun constrain(index: Int,view: ViewportTransform): ViewportTransform {
        val size = paper*view.scale
        fun axis(offset: Float,extent: Float,screen: Float) =
            if (extent <= screen) (screen-extent)/2 else offset.coerceIn(screen-extent,0f)
        val top = if (!continuous) axis(view.offset.y,size.y,window.y) else {
            val first = gap + distance(0, index, view.scale)
            val end = window.y - distance(index, last+1, view.scale)
            if (end >= first) (first+end)/2 else view.offset.y.coerceIn(end,first)
        }
        return view.copy(offset=Vec2(axis(view.offset.x,size.x,window.x),top))
    }

    fun navigate(index: Int,view: ViewportTransform,pivot: Vec2,delta: Vec2,factor: Float): Pair<Int,ViewportTransform> {
        val scale = (view.scale*factor).coerceIn(minScale,ViewportTransform.MAX)
        val zoomed = if (scale==view.scale) view else view.zoom(scale/view.scale,pivot)
        val next = constrain(index,zoomed.pan(delta))
        if (!continuous) return index to next
        val center = window.y / 2 - next.offset.y
        var lo = 0
        var hi = last
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (distance(index, mid, next.scale) <= center) lo = mid else hi = mid - 1
        }
        return lo to relative(index, lo, next)
    }
}

/** Track all contacts (including historical motion), so a pinch returning to its origin cannot undo. */
internal class TapSequence(private val slop: Int) {
    private val starts = mutableMapOf<Int,Vec2>()
    private var started = 0L
    private var touches = 0
    var moved = false
        private set
    var maximum = 0
        private set

    fun reset(time: Long) {
        starts.clear()
        started = time
        maximum = 0
        touches = 0
        moved = false
    }
    fun down(id: Int,p: Vec2,count: Int) {
        starts[id] = p
        touches++
        maximum = max(maximum,count)
    }
    fun track(id: Int,p: Vec2) {
        val first = starts[id] ?: return
        if ((p-first).length() > slop) moved = true
    }
    fun tapCount(time: Long) =
        if (!moved && time-started in 0L..275L && maximum == touches) maximum else 0
}
