package com.inkslate.canvas

import java.util.UUID
import kotlin.math.*

enum class EraseMode { STROKE, PRECISION_SPLIT }

object Eraser {
    // Intersect A+tD with each end disk and the rectangle connecting them.
    // Working in parameter space also catches fast swipes between samples.
    private fun cuts(a: Vec2, d: Vec2, path: List<Vec2>, radius: Float): List<Pair<Float,Float>> {
        val ranges = mutableListOf<Pair<Float,Float>>()
        fun add(lo: Float, hi: Float) {
            if (lo <= hi && hi >= 0f && lo <= 1f) ranges.add(max(0f,lo) to min(1f,hi))
        }
        val length = d.length()
        val dir = if (length > 0) d*(1f/length) else Vec2(0f,0f)
        path.forEachIndexed { i,c ->
            val v = c-a
            if (length == 0f) {
                if (v.length() <= radius) add(0f,1f)
            } else {
                val projection = v.dot(dir)
                val dist = v.dot(dir.normal())
                val square = radius*radius - dist*dist
                if (square >= 0) {
                    val half = sqrt(square)
                    add((projection-half)/length,(projection+half)/length)
                }
            }
            if (i == 0) return@forEachIndexed
            val axis = path[i-1]-c
            val span = axis.length()
            if (span <= .00001f) return@forEachIndexed
            val unit = axis*(1f/span)
            var lo = 0f
            var hi = 1f
            fun slab(n: Vec2,start: Float,end: Float) {
                val speed = d.dot(n)
                val origin = (a-c).dot(n)
                if (abs(speed) < .000001f) {
                    if (origin !in start..end) hi = -1f
                } else {
                    val p = (start-origin)/speed
                    val q = (end-origin)/speed
                    lo = max(lo,min(p,q))
                    hi = min(hi,max(p,q))
                }
            }
            slab(unit,0f,span)
            slab(unit.normal(),-radius,radius)
            add(lo,hi)
        }
        return ranges.sortedBy { it.first }
    }

    fun erase(s: StrokeElement, path: List<Vec2>, radius: Float, mode: EraseMode): List<StrokeElement> {
        require(radius.isFinite() && radius > 0f)
        if (path.isEmpty()) return listOf(s)
        val pieces = mutableListOf<StrokeElement>()
        var active = mutableListOf<StrokePoint>()
        var touched = false
        fun append(p: StrokePoint) {
            if (active.isEmpty() || (active.last().pos-p.pos).length() > .0001f) active.add(p)
        }
        fun finish() {
            if (active.size > 1) pieces.add(s.copy(id = UUID.randomUUID().toString(),points = active))
            active = mutableListOf()
        }
        val points = s.points
        for (i in 0 until max(1,points.lastIndex)) {
            val a = points[i]
            val b = points.getOrElse(i+1) { a }
            val r = radius + max(Brush.width(s,a),Brush.width(s,b))/2
            val intervals = cuts(a.pos,b.pos-a.pos,path,r)
            if (intervals.isNotEmpty() && mode == EraseMode.STROKE) return emptyList()
            var cursor = 0f
            for ((lo,hi) in intervals) {
                if (hi <= cursor || hi <= lo) continue
                touched = true
                if (lo > cursor) {
                    append(a.interpolate(b,cursor))
                    append(a.interpolate(b,lo))
                }
                finish()
                cursor = hi
            }
            if (cursor < 1f) { append(a.interpolate(b,cursor)); append(b) }
        }
        finish()
        return if (touched) pieces else listOf(s)
    }
}
