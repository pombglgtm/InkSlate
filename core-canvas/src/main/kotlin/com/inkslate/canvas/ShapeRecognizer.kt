package com.inkslate.canvas

import kotlin.math.*

/** Runs once at the end of a hold. Distances are world coordinates per physical dp. */
object ShapeRecognizer {
    fun recognize(points: List<Vec2>, unit: Float = 1f): ShapeGeometry? {
        if (points.size < 2 || !unit.isFinite() || unit <= 0f) return null
        val first = points.first()
        val last = points.last()
        val span = Bounds.of(points)
        val size = hypot(span.width,span.height)
        if (size < 24*unit) return null
        if (straight(points, unit)) return ShapeGeometry(ShapeKind.LINE,listOf(first,snap(first,last)))
        // Limit work from long, densely sampled strokes. Preserve both endpoints.
        val ring = if (points.size <= 512) points else List(512) {
            points[(it.toLong()*points.lastIndex/511).toInt()]
        }
        if ((first-last).length() > size*.17f) return arrow(ring,unit)
        val travel = ring.zipWithNext { a,b -> (a-b).length() }.sum()+(first-last).length()
        if (travel !in 1.9f*size..3.65f*size) return null
        return polygon(ring,size,unit) ?: ellipse(ring)
    }

    private fun arrow(p: List<Vec2>, unit: Float): ShapeGeometry? {
        val start = p.first()
        // A retraced V may finish a pixel beyond the first tip. Use the first turning
        // point near the maximum reach, keeping the retraced hook out of the shaft.
        val reach = p.map { (it-start).length() }
        val threshold = reach.max() - max(2f*unit,reach.max()*.025f)
        val first = reach.indexOfFirst { it >= threshold }
        val end = (first..p.lastIndex).firstOrNull { reach[it] < threshold } ?: return null
        val i = (first until end).maxBy { reach[it] }
        if (i == 0 || i == p.lastIndex || !straight(p.subList(0,i+1),unit)) return null
        val tip = p[i]
        val length = (tip-start).length()
        val axis = (start-tip).unit()
        val hook = p.subList(i,p.size)
        val turns = simplify(hook, max(1.8f*unit,.025f*length))
        if (turns.size !in 2..5) return null
        var side = 0f
        for (point in turns.drop(1)) {
            val v = (point-tip)*(1f/length)
            if (v.length() < .06f) continue
            val along = v.dot(axis)
            val across = v.dot(axis.normal())
            if (along !in .085f.. .52f || abs(across) < .055f ||
                abs(across)/along !in .24f..2.25f || v.length() > .57f) return null
            if (side*across > 0f) return null
            side = across
        }
        if (side == 0f) return null
        return ShapeGeometry(ShapeKind.ARROW,listOf(start,tip))
    }

    /** Bounded Douglas-Peucker. A contour with many corners is handwriting, not a polygon. */
    private fun simplify(p: List<Vec2>, tolerance: Float): List<Vec2> {
        val result = mutableListOf(p.first())
        fun visit(a: Int, b: Int) {
            if (result.size > 8) return
            var best = -1
            var distance = tolerance
            for (i in a+1 until b) {
                val d = p[i].distanceToLine(p[a],p[b])
                if (d > distance) {
                    distance = d
                    best = i
                }
            }
            if (best == -1) result.add(p[b]) else {
                visit(a,best)
                visit(best,b)
            }
        }
        visit(0,p.lastIndex)
        return result
    }

    private fun polygon(ring: List<Vec2>, size: Float, unit: Float): ShapeGeometry? {
        // Cut at a diameter so starting halfway along an edge doesn't create a fifth corner.
        fun far(i: Int) = ring.indices.maxBy { (ring[it]-ring[i]).length() }
        val a = far(0)
        val b = far(a)
        fun arc(i: Int,j: Int) = if (j > i) ring.subList(i,j+1) else ring.drop(i)+ring.take(j+1)
        val tolerance = max(.032f*size,1.45f*unit)
        val corners = simplify(arc(a,b),tolerance).dropLast(1)+simplify(arc(b,a),tolerance).dropLast(1)
        if (corners.size !in 3..4) return null
        val sides = corners.mapIndexed { i,p -> corners[(i+1)%corners.size]-p }
        if (sides.any { it.length() < .14f*size }) return null
        val angles = sides.mapIndexed { i,v -> v.unit().dot(sides[(i+1)%sides.size].unit()) }
        if (corners.size == 3) {
            if (angles.any { abs(it) > .963f }) return null
            return ShapeGeometry(ShapeKind.TRIANGLE,corners)
        }
        if (angles.any { abs(it) > .23f }) return null
        val c = (corners[0]+corners[1]+corners[2]+corners[3])*.25f
        val x = (sides[0]-sides[2])*.25f
        val normal = x.unit().normal()
        val y = normal*((sides[1]-sides[3]).dot(normal)*.25f)
        val rect = listOf(c-x-y,c+x-y,c+x+y,c-x+y)
        if (rect.indices.any { (rect[it]-corners[it]).length() > tolerance*1.6f }) return null
        return ShapeGeometry(ShapeKind.RECTANGLE,rect)
    }

    private fun ellipse(ring: List<Vec2>): ShapeGeometry? {
        // Equal arc-length samples remove writing-speed bias from the principal axes.
        val cycle = ring+ring.first()
        val cumulative = FloatArray(cycle.size)
        for (i in 1..cycle.lastIndex) cumulative[i] = cumulative[i-1] + (cycle[i]-cycle[i-1]).length()
        var j = 1
        val samples = List(128) { k ->
            val at = cumulative.last()*k/128
            while (j < cycle.lastIndex && cumulative[j] < at) j++
            cycle[j-1] + (cycle[j]-cycle[j-1])*((at-cumulative[j-1])/
                (cumulative[j]-cumulative[j-1]).coerceAtLeast(.0001f))
        }
        val origin = samples.reduce(Vec2::plus)*(1f/samples.size)
        var xx = 0f
        var xy = 0f
        for (p in samples) {
            val (x,y) = p-origin
            xx += x*x-y*y
            xy += 2*x*y
        }
        val angle = atan2(xy,xx)*.5f
        val local = samples.map { (it-origin).rotate(-angle) }
        val box = Bounds.of(local)
        val a = box.width*.5f
        val b = box.height*.5f
        if (min(a,b) < .14f*max(a,b)) return null
        var error = 0f
        var sweep = 0f
        var prev = 0f
        for ((i,p) in (local+local.first()).withIndex()) {
            val q = p-box.center
            val x = q.x/a
            val y = q.y/b
            val residual = abs(hypot(x,y)-1f)
            if (residual > .16f) return null
            error += residual
            val theta = atan2(y,x)
            if (i != 0) {
                val step = abs(theta-prev)
                sweep += min(step,2f*PI.toFloat()-step)
            }
            prev = theta
        }
        if (error/local.size > .055f || sweep !in 5.8f..7.1f) return null
        val c = origin+box.center.rotate(angle)
        val circle = a/b in .85f..1.18f
        val r = (a+b)/2f
        val u = Vec2(if (circle) r else a,0f).rotate(angle)
        val v = Vec2(0f,if (circle) r else b).rotate(angle)
        return ShapeGeometry(if (circle) ShapeKind.CIRCLE else ShapeKind.ELLIPSE,listOf(c,c+u,c+v))
    }

    private fun straight(path: List<Vec2>, unit: Float): Boolean {
        val a = path.first()
        val b = path.last()
        val width = (a-b).length()
        if (width < .1f) return false
        val tolerance = max(1.5f*unit, .037f*width)
        val axis = (b-a).unit()
        var furthest = 0f
        for (p in path) {
            if (p.distanceToLine(a,b) > tolerance) return false
            val distance = (p-a).dot(axis)
            if (distance < furthest - tolerance*1.3f) return false
            furthest = max(distance, furthest)
        }
        return true
    }

    private fun snap(start: Vec2,end: Vec2): Vec2 {
        val d = end-start
        val angle = atan2(d.y,d.x)
        val step = (PI/4).toFloat()
        val target = round(angle/step)*step
        return if (abs(target-angle) <= PI/30) start+d.rotate(target-angle) else end
    }
}
