package com.inkslate.canvas

import kotlinx.serialization.Serializable
import kotlin.math.*

fun Vec2.rotate(angle: Float) = this * cos(angle) + normal() * sin(angle)

/** Horizontal snap for markers and study tape. Preserve the real x, including right-to-left strokes. */
fun stripEnd(start: Vec2, end: Vec2): Vec2 {
    val delta = end-start
    val angle = Math.toDegrees(atan2(abs(delta.y.toDouble()),abs(delta.x.toDouble())))
    // Round away the last few ulps of a sampled 6° endpoint.
    return if (round(angle*10000.0) <= 60000.0) Vec2(end.x,start.y) else end
}
fun Vec2.unit() = if (length() > .00001f) this * (1f / length()) else Vec2(1f, 0f)
fun Vec2.distanceToLine(a: Vec2, b: Vec2): Float {
    val v = b - a
    val lengthSquared = v.dot(v)
    val t = if (lengthSquared == 0f) 0f else ((this-a).dot(v) / lengthSquared).coerceIn(0f, 1f)
    return (this - (a + v*t)).length()
}

val Bounds.width get() = r-l
val Bounds.height get() = b-t
fun Bounds.move(delta: Vec2) = Bounds(l+delta.x,t+delta.y,r+delta.x,b+delta.y)

@Serializable enum class ShapeKind { LINE, CIRCLE, ELLIPSE, RECTANGLE, TRIANGLE, ARROW }

/** World-space vertices. An ellipse stores its centre and the positive endpoints of two axes. */
@Serializable
data class ShapeGeometry(val kind: ShapeKind, val nodes: List<Vec2>) {
    init {
        val count = when (kind) {
            ShapeKind.LINE, ShapeKind.ARROW -> 2
            ShapeKind.RECTANGLE -> 4
            else -> 3
        }
        require(nodes.size == count)
    }
    val round get() = kind == ShapeKind.CIRCLE || kind == ShapeKind.ELLIPSE
    val handles: List<Vec2> get() = if (!round) nodes else listOf(
        nodes[1],nodes[2],nodes[0]*2f-nodes[1],nodes[0]*2f-nodes[2])

    val bounds: Bounds get() {
        if (!round) return Bounds.of(paths().flatten())
        val (c,a,b) = nodes
        val x = hypot(a.x-c.x,b.x-c.x)
        val y = hypot(a.y-c.y,b.y-c.y)
        return Bounds(c.x-x,c.y-y,c.x+x,c.y+y)
    }

    fun paths(): List<List<Vec2>> = when (kind) {
        ShapeKind.LINE -> listOf(nodes)
        ShapeKind.ARROW -> {
            val tip = nodes[1]
            val hook = (nodes[0]-tip)*.22f
            listOf(nodes, listOf(tip+hook.rotate(.48f),tip,tip+hook.rotate(-.48f)))
        }
        ShapeKind.RECTANGLE, ShapeKind.TRIANGLE -> listOf(nodes + nodes.first())
        ShapeKind.CIRCLE, ShapeKind.ELLIPSE -> {
            val (c,a,b) = nodes
            val steps = (sqrt(max((a-c).length(),(b-c).length()))*14f).toInt().coerceIn(64,512)
            val path = List(steps) {
                val t = (it*2*PI/steps).toFloat()
                c + (a-c)*cos(t) + (b-c)*sin(t)
            }
            listOf(path + path.first())
        }
    }

    fun mapped(transform: (Vec2) -> Vec2) = copy(nodes = nodes.map(transform))

    /** Drag one control without baking an axis-aligned envelope into rotated geometry. */
    fun moveHandle(index: Int, target: Vec2): ShapeGeometry {
        require(index in handles.indices)
        val p = nodes.toMutableList()
        when (kind) {
            ShapeKind.CIRCLE, ShapeKind.ELLIPSE -> {
                val axis = index % 2 + 1
                val other = 3-axis
                val c = nodes.first()
                val v = (target-c) * (if (index >= 2) -1f else 1f)
                if (v.length() < .1f) return this
                val radius = if (kind == ShapeKind.CIRCLE) v.length() else (nodes[other]-c).length()
                p[axis] = c+v
                p[other] = c+v.unit().normal()*(if (axis == 1) radius else -radius)
            }
            ShapeKind.RECTANGLE -> {
                val fixed = nodes[(index+2)%4]
                val axis = (nodes[(index+1)%4] - fixed).unit()
                val span = target - fixed
                val side = axis * span.dot(axis)
                if (side.length() < .1f || (span-side).length() < .1f) return this
                p[index] = target
                p[(index+1)%4] = fixed+side
                p[(index+3)%4] = target-side
            }
            else -> {
                if (p.any { (it-target).length() < .1f }) return this
                p[index] = target
            }
        }
        return copy(nodes=p)
    }
}
