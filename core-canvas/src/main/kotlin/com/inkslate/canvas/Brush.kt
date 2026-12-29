package com.inkslate.canvas

import kotlin.math.*

object Brush {
    fun width(stroke: StrokeElement,p: StrokePoint) = width(stroke.brushType,stroke.baseWidth,p)

    fun width(type: BrushType,baseWidth: Float,p: StrokePoint): Float {
        if (type != BrushType.FOUNTAIN_PEN) return baseWidth
        val pressure = p.pressure.takeIf { it > 0f }?.coerceAtMost(1f) ?: .48f
        val tilt = hypot(p.tiltX,p.tiltY).coerceAtMost(1.57f)
        return baseWidth * (.24f + .85f * sqrt(pressure) + .13f * tilt)
    }

    /** Neighbours set the tangent at a clipped join. Only the actual stroke ends get caps. */
    data class Part(
        val samples: List<StrokePoint>,
        val before: StrokePoint? = null,
        val after: StrokePoint? = null
    )

    fun smooth(raw: List<StrokePoint>) = part(raw).samples

    // Span i is the quadratic controlled by filtered point i. The same sampling rule
    // is used for the whole page and for the moving window on the rendering thread.
    fun part(raw: List<StrokePoint>,firstSpan: Int = 1,lastSpan: Int = raw.size-2): Part {
        if (raw.size < 3) return Part(raw.toList())
        require(firstSpan in 1..lastSpan && lastSpan <= raw.size-2)
        val filtered = raw.mapIndexed { i,p ->
            if (i == 0 || i == raw.lastIndex) p
            else p.interpolate(raw[i-1].interpolate(raw[i+1],.5f),.16f)
        }
        val path = ArrayList<StrokePoint>(raw.size*3)
        var start = 0
        var end = 0
        path.add(raw.first())
        for (i in 1 until filtered.lastIndex) {
            if (i == firstSpan) start = path.lastIndex
            val a = path.last()
            val b = filtered[i]
            val c = if (i == filtered.lastIndex-1) raw.last() else b.interpolate(filtered[i+1],.5f)
            val steps = ((c.pos-a.pos).length()/3).toInt().coerceIn(2,6)
            for (step in 1..steps) {
                val t = step.toFloat()/steps
                path.add(a.interpolate(b,t).interpolate(b.interpolate(c,t),t))
            }
            if (i == lastSpan) end = path.lastIndex
        }
        if (start == 0 && end == path.lastIndex) return Part(path)
        return Part(path.subList(start,end+1).toList(),path.getOrNull(start-1),path.getOrNull(end+1))
    }

    fun ribbon(s: StrokeElement,path: List<StrokePoint> = smooth(s.points)) = ribbon(s.baseWidth,Part(path))

    fun ribbon(baseWidth: Float,part: Part): List<Vec2> {
        val path = part.samples
        val left = ArrayList<Vec2>(2*path.size+14)
        val right = ArrayList<Vec2>(path.size)
        path.forEachIndexed { i,p ->
            val prev = (path.getOrNull(i-1) ?: part.before ?: p).pos
            val next = (path.getOrNull(i+1) ?: part.after ?: p).pos
            // A reversal, or consecutive samples at rest, must give the same rail in a
            // clipped part and the full path, independently of any earlier samples.
            val tangent = (next-prev).takeIf { it.length() > .0001f } ?: (p.pos-prev)
            val len = tangent.length()
            val normal = if (len > .0001f) tangent.normal() * (1f/len) else Vec2(0f,1f)
            val edge = normal * (width(BrushType.FOUNTAIN_PEN,baseWidth,p)/2)
            left.add(p.pos + edge)
            right.add(p.pos - edge)
        }
        fun cap(p: StrokePoint,start: Vec2) {
            val v = start - p.pos
            for (i in 1..7) {
                val a = (-PI*i/8).toFloat()
                left.add(p.pos + v * cos(a) + v.normal() * sin(a))
            }
        }
        if (part.after == null) cap(path.last(),left.last())
        left.addAll(right.asReversed())
        if (part.before == null) cap(path.first(),right.first())
        return left
    }
}
