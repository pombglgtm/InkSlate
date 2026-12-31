package com.inkslate.canvas

import kotlin.math.*
import java.util.UUID

enum class LayerStep { FRONT, BACK, UP, DOWN }

// PageCodec's StrokePoint has always limited coordinates to ±10 million. Check
// the entire selection before building a command, including cross-page paste.
fun Vec2.writable() = abs(x) <= WORLD_LIMIT && abs(y) <= WORLD_LIMIT

private fun Vec2.moved(center: Vec2,delta: Vec2,scale: Float,radians: Float) =
    if (scale == 1f && radians == 0f) this + delta
    else (center + delta) + ((this-center)*scale).rotate(radians)

internal fun Bounds.canMove(center: Vec2,delta: Vec2,scale: Float,radians: Float): Boolean =
    delta.length() < 3*WORLD_LIMIT &&
        corners.all { it.moved(center,delta,scale,radians).writable() }

class PaneSelection internal constructor(
    internal val owner: String, internal val elements: List<SceneElement>, internal val center: Vec2
)

/** Legacy pages put translucent highlights underneath ordinary ink. An explicit layer
 * operation materializes that order into zIndex for all renderers. */
val sceneOrder = compareBy<SceneElement>({ it !is StrokeElement || !it.underlay }, { it.zIndex })
fun PageScene.renderList() = elements.filterNot { it is StrokeElement && it.brushType == BrushType.LASER }
    .sortedWith(sceneOrder)

fun ShapeElement.withHandle(index: Int, target: Vec2): ShapeElement {
    val next = figure.moveHandle(index,target)
    return copy(frame=next.bounds,geometry=next)
}

fun BoxElement.handles(): List<Vec2> = when (this) {
    is ShapeElement -> figure.handles
    else -> frame.corners.map { toWorld(it) }
}

fun BoxElement.resized(index: Int, target: Vec2): BoxElement {
    if (this is ShapeElement) return withHandle(index,target)
    val fixed = frame.corners[(index+2)%4]
    val anchor = toWorld(fixed)
    val span = toLocal(target)-fixed
    val old = frame.corners[index]-fixed
    var w = max(2f,span.x*sign(old.x))
    var h = max(2f,span.y*sign(old.y))
    if (this is ImageElement || this is ExcerptCardElement) {
        val ratio = max(w/width.coerceAtLeast(.1f),h/height.coerceAtLeast(.1f))
        w = width*ratio
        h = height*ratio
    }
    if (max(w,h)>1e6f) return this
    val center = anchor+Vec2(w*sign(old.x),h*sign(old.y)).rotate(rotation)*.5f
    val box = Bounds(center.x-w/2,center.y-h/2,center.x+w/2,center.y+h/2)
    return when (this) {
        is TextElement -> copy(frame=box)
        is ImageElement -> copy(frame=box)
        is ExcerptCardElement -> copy(frame=box)
        is TapeElement -> if (TapeElement.validFrame(box,rotation)) copy(frame=box) else this
        else -> this
    }
}

internal fun SceneElement.intersects(poly: List<Vec2>): Boolean {
    fun area(outline: List<Vec2>) = inside(poly.first(),outline) ||
        intersectsPolygon(outline+outline.first(),poly)
    return when (this) {
        is StrokeElement -> intersectsPolygon(points.map { it.pos },poly)
        is ShapeElement -> figure.paths().any { intersectsPolygon(it,poly) }
        is ImageElement -> area(outline)
        is BoxElement -> area(frame.corners.map { toWorld(it) })
    }
}

internal fun SceneElement.moved(center: Vec2, delta: Vec2, scale: Float, radians: Float,
                                color: Int?, duplicate: Boolean): SceneElement? {
    val translating = scale == 1f && radians == 0f
    // A large selection can put its pivot far from a tiny object.
    // Do not round-trip coordinates through that pivot to change only a style.
    if (translating && delta.x == 0f && delta.y == 0f && !duplicate) {
        if (color == null) return this
        return when (this) {
            is StrokeElement -> copy(colorArgb=color)
            is ShapeElement -> copy(colorArgb=color)
            is TextElement -> copy(colorArgb=color)
            is TapeElement -> copy(colorArgb=color or 0xff000000.toInt())
            is ImageElement, is ExcerptCardElement -> this
        }
    }
    fun move(p: Vec2) = p.moved(center,delta,scale,radians)
    val newId = if (duplicate) UUID.randomUUID().toString() else id
    if (this is StrokeElement) return copy(id=newId,colorArgb=color ?: colorArgb,
        baseWidth=(baseWidth*scale).coerceIn(.01f,1024f),points=points.map { it.at(move(it.pos)) })
    this as BoxElement
    val c = move(frame.center)
    val w = frame.width*scale/2
    val h = frame.height*scale/2
    val box = if (translating) frame.move(delta) else Bounds(c.x-w,c.y-h,c.x+w,c.y+h)
    val turn = if (radians == 0f) rotation else {
        val angle = Math.toDegrees(rotation.toDouble()+radians)
        val degrees = normalizedDegrees((round(angle*10000.0)/10000.0).toFloat())
        Math.toRadians(degrees.toDouble()).toFloat()
    }
    return when (this) {
        is ShapeElement -> {
            val next = figure.mapped(::move)
            copy(id=newId,frame=next.bounds,geometry=next,rotation=turn,colorArgb=color ?: colorArgb,
                lineWidth=(lineWidth*scale).coerceIn(.01f,1024f))
        }
        is TextElement -> copy(id=newId,frame=box,colorArgb=color ?: colorArgb,rotation=turn,
            fontSize=(fontSize*scale).coerceIn(.1f,2048f))
        is ImageElement -> copy(id=newId,frame=box,rotation=turn)
        is TapeElement -> if (TapeElement.validFrame(box,turn)) copy(id=newId,frame=box,
            rotation=turn,colorArgb=(color ?: colorArgb) or 0xff000000.toInt()) else null
        is ExcerptCardElement -> copy(id=newId,frame=box,rotation=turn,
            excerptId=if (duplicate) UUID.randomUUID().toString() else excerptId)
    }
}
