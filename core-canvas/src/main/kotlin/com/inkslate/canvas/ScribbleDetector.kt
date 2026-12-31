package com.inkslate.canvas

import kotlin.math.*

/** Tests a completed raw pen path, in screen dp. Detect a scrub along any direction,
 * not just a cluster of high-curvature points (letters, loops or a shaky pen tip). */
object ScribbleDetector {
    fun recognizes(points: List<StrokePoint>, unit: Float) = recognizedPath(points,unit) != null

    /** Only the completed passes, never an outgoing lift tail, can erase anything. */
    internal fun recognizedPath(points: List<StrokePoint>, unit: Float): List<StrokePoint>? {
        if (points.size < 5 || !unit.isFinite() || unit <= 0f) return null
        val elapsed = points.last().timestampMs-points.first().timestampMs
        if (elapsed !in 1L..1250L) return null

        // Two farthest-point sweeps give the long axis without privileging x or y.
        fun farthest(p: Vec2) = points.maxBy { (it.pos-p).length() }.pos
        val origin = farthest(points.first().pos)
        val diameter = farthest(origin)-origin
        val span = diameter.length()
        if (span < 18f*unit) return null
        val axis = diameter*(1f/span)
        val normal = axis.normal()
        val hysteresis = max(3f*unit,span*.12f)
        var low = 0f
        var high = 0f
        var from = points.first()
        var tip = from
        var direction = 0
        var previous: Vec2? = null
        var passes = 0
        var travel = 0f
        var tipIndex = 0
        var lastComplete = 0
        var midpoint = 0f
        var drift = 0f
        var sideways = 0f
        fun pass(): Boolean {
            val leg = tip.pos-from.pos
            val advance = abs(leg.dot(axis))
            if (advance < span*.54f || tip.timestampMs-from.timestampMs > 330L) return false
            // More than 126 degrees between adjacent passes. Each traverses the centre.
            previous?.let { if (it.dot(leg) > -.60f*it.length()*leg.length()) return false }
            // Track the centre of each pass, not its alternating tips. Narrow cursive
            // letters can have steep turns but steadily advance across the line.
            val next = ((tip.pos-origin)+(from.pos-origin)).dot(normal)*.5f
            if (passes > 0) {
                drift += next-midpoint
                sideways += abs(next-midpoint)
            }
            midpoint = next
            lastComplete = tipIndex
            previous = leg
            passes++
            travel += advance
            from = tip
            return true
        }
        for (i in 1..points.lastIndex) {
            val point = points[i]
            if (point.timestampMs-points[i-1].timestampMs !in 0L..215L) return null
            val transverse = (point.pos-origin).dot(normal)
            low = min(low,transverse)
            high = max(high,transverse)
            if (high-low > .55f*span) return null
            val delta = (point.pos-tip.pos).dot(axis)
            if (direction == 0) {
                if (abs(delta) < hysteresis) continue
                direction = if (delta > 0f) 1 else -1
            }
            if (direction*delta <= -hysteresis) {
                if (!pass()) return null
                direction = -direction
            } else if (direction*delta <= 0f) continue
            tip = point
            tipIndex = i
        }
        if ((tip.pos-from.pos).length() > .22f*span && !pass()) return null
        if (passes < 4 || travel < 3f*span || travel < .20f*unit*elapsed) return null
        if (abs(drift) >= .15f*span && abs(drift) >= .80f*sideways) return null
        if ((points.last().pos-points.first().pos).length() > .28f*travel) return null
        return points.subList(0,lastComplete+1)
    }
}
