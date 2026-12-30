package com.inkslate.canvas

import kotlin.math.*

fun normalizedDegrees(value: Float): Float {
    require(value.isFinite())
    val mod = value % 360f
    return if (mod == 0f) 0f else if (mod > 0f) mod else (360f + mod) % 360f
}

fun snapDegrees(value: Float): Float {
    val angle = normalizedDegrees(value)
    val nearest = round(angle / 45f) * 45f
    return if (abs(nearest - angle) <= 4f) normalizedDegrees(nearest) else angle
}

/** Local, unrotated bounds and clockwise page angle. A group's pivot stays fixed even
 * when the centre of its new axis-aligned spatial-index bounds moves. */
data class SelectionFrame(val box: Bounds, val degrees: Float = 0f) {
    init { require(degrees in 0f..<360f) }
    val center get() = box.center
    val radians get() = Math.toRadians(degrees.toDouble()).toFloat()
    fun point(local: Vec2) = center + (local-center).rotate(radians)
    val corners get() = box.corners.map(::point)
    fun handle(gap: Float) = point(Vec2(center.x,box.t-gap))
    fun contains(p: Vec2) = center + (p-center).rotate(-radians) in box

    fun turnTo(target: Float,bounds: Bounds): SelectionFrame? {
        if (!target.isFinite()) return null
        val next = copy(degrees=normalizedDegrees(target))
        // Use the same world guard on every preview and at commit. Never clamp
        // individual vertices, which would shear a mixed selection.
        if (!bounds.canMove(center,Vec2(0f,0f),1f,turnRadians(next.degrees))) return null
        return next.takeIf { it.corners.all(Vec2::writable) }
    }

    internal fun turnRadians(target: Float) =
        Math.toRadians((target.toDouble()-degrees).IEEErem(360.0)).toFloat()

    fun moved(delta: Vec2,scale: Float,turn: Float): SelectionFrame {
        val bounds = if (scale == 1f) box.move(delta) else
            Bounds.of(box.corners.map { center+delta+(it-center)*scale })
        return SelectionFrame(bounds,normalizedDegrees(degrees+Math.toDegrees(turn.toDouble()).toFloat()))
    }

    fun target(start: Vec2,current: Vec2): Float? {
        if (current == start) return degrees
        val a = start-center
        val b = current-center
        if (a.length() <= .00001f || b.length() <= .00001f) return null
        val delta = atan2(b.y.toDouble(),b.x.toDouble())-atan2(a.y.toDouble(),a.x.toDouble())
        // atan2 of Float pointer coordinates can miss an exact 4° boundary by a few ulps.
        val angle = round((degrees+Math.toDegrees(delta))*10000.0)/10000.0
        return snapDegrees(angle.toFloat())
    }
}

internal fun BoxElement.selectionFrame(): SelectionFrame {
    if (this !is ShapeElement) return SelectionFrame(frame,normalizedDegrees(rotationDeg))
    // Shapes store world-space vertices, not a local box plus a rotation. The first
    // edge (or the positive x-axis of an ellipse) supplies their local orientation.
    val axis = figure.nodes[1]-figure.nodes[0]
    val angle = atan2(axis.y,axis.x)
    val pivot = figure.nodes[0]
    val local = figure.mapped { (it-pivot).rotate(-angle) }.bounds.expand(lineWidth/2)
    val center = pivot+local.center.rotate(angle)
    return SelectionFrame(local.move(center-local.center),normalizedDegrees(Math.toDegrees(angle.toDouble()).toFloat()))
}
