package com.inkslate.canvas

import kotlin.math.*

object Brush {
    fun width(stroke: StrokeElement, p: StrokePoint): Float {
        if (stroke.brushType != BrushType.FOUNTAIN_PEN) return stroke.baseWidth
        val pressure = p.pressure.takeIf { it > 0f }?.coerceAtMost(1f) ?: .48f
        val tilt = hypot(p.tiltX,p.tiltY).coerceAtMost(1.57f)
        return stroke.baseWidth * (.24f + .85f * sqrt(pressure) + .13f * tilt)
    }

    // A convex quadratic spline stays inside the indexed hull. Keep original end points.
    fun smooth(raw: List<StrokePoint>): List<StrokePoint> {
        if (raw.size < 3) return raw
        val filtered = raw.mapIndexed { i, p ->
            if (i == 0 || i == raw.lastIndex) p
            else p.interpolate(raw[i-1].interpolate(raw[i+1],.5f),.16f)
        }
        return buildList {
            add(raw.first())
            for (i in 1 until filtered.lastIndex) {
                val a = last()
                val b = filtered[i]
                val c = if (i == filtered.lastIndex - 1) raw.last() else b.interpolate(filtered[i+1],.5f)
                val steps = ((c.pos-a.pos).length()/3).toInt().coerceIn(2,6)
                for (step in 1..steps) {
                    val t = step.toFloat()/steps
                    add(a.interpolate(b,t).interpolate(b.interpolate(c,t),t))
                }
            }
        }
    }

    fun ribbon(s: StrokeElement, path: List<StrokePoint> = smooth(s.points)): List<Vec2> {
        val left = ArrayList<Vec2>()
        val right = ArrayList<Vec2>()
        var normal = Vec2(0f,1f)
        path.forEachIndexed { i, p ->
            val tangent = path[min(i+1,path.lastIndex)].pos - path[max(i-1,0)].pos
            val len = tangent.length()
            if (len > .0001f) normal = tangent.normal() * (1f/len)
            val edge = normal * (width(s,p)/2)
            left.add(p.pos + edge)
            right.add(p.pos - edge)
        }
        // Semicircular caps meet the two rails tangentially.
        fun cap(p: StrokePoint, start: Vec2) {
            val v = start - p.pos
            for (i in 1..7) {
                val a = (-PI*i/8).toFloat()
                left.add(p.pos + v * cos(a) + v.normal() * sin(a))
            }
        }
        cap(path.last(),left.last())
        left.addAll(right.asReversed())
        cap(path.first(),right.first())
        return left
    }
}
