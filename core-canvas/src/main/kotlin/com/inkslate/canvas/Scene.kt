package com.inkslate.canvas

import kotlinx.serialization.*
import kotlin.math.*

@Serializable
data class Vec2(val x: Float, val y: Float) {
    init { require(x.isFinite() && y.isFinite()) }
    operator fun plus(v: Vec2) = Vec2(x + v.x, y + v.y)
    operator fun minus(v: Vec2) = Vec2(x - v.x, y - v.y)
    operator fun times(f: Float) = Vec2(x * f, y * f)
    fun dot(v: Vec2) = x * v.x + y * v.y
    fun length() = hypot(x, y)
    fun normal() = Vec2(-y, x)
}

@Serializable
data class Bounds(val l: Float, val t: Float, val r: Float, val b: Float) {
    init { require(l <= r && t <= b && listOf(l,t,r,b).all { it.isFinite() }) }
    val center get() = Vec2((l+r)/2, (t+b)/2)
    val corners get() = listOf(Vec2(l,t), Vec2(r,t), Vec2(r,b), Vec2(l,b))
    fun expand(d: Float) = Bounds(l-d,t-d,r+d,b+d)
    fun intersects(a: Bounds) = l <= a.r && r >= a.l && t <= a.b && b >= a.t
    operator fun contains(v: Vec2) = v.x in l..r && v.y in t..b
    fun distance(v: Vec2) = (v - Vec2(v.x.coerceIn(l,r),v.y.coerceIn(t,b))).length()
    companion object {
        fun of(p: List<Vec2>) = Bounds(p.minOf { it.x },p.minOf { it.y },p.maxOf { it.x },p.maxOf { it.y })
    }
}

data class ViewportTransform(val scale: Float = 1f, val offset: Vec2 = Vec2(0f,0f)) {
    init { require(scale in MIN..MAX) }
    fun screen(world: Vec2) = world * scale + offset
    fun world(screen: Vec2) = (screen - offset) * (1f / scale)
    fun pan(delta: Vec2) = copy(offset = offset + delta)
    fun zoom(factor: Float, pivot: Vec2): ViewportTransform {
        val next = (scale * factor).coerceIn(MIN, MAX)
        return ViewportTransform(next, pivot - world(pivot) * next)
    }
    companion object { const val MIN = .03f; const val MAX = 12f }
}

enum class PaperSize(val width: Int, val height: Int) {
    A4(840,1188), B5(704,1000), RATIO_16_9(1280,720), CUSTOM(900,1200)
}
enum class PageTemplate { BLANK, RULED, DOTTED, GRID, CORNELL }
@Serializable enum class BrushType { FOUNTAIN_PEN, BALLPOINT, HIGHLIGHTER, DASHED, LASER }

@Serializable
data class StrokePoint(
    val x: Float, val y: Float, @SerialName("p") val pressure: Float,
    @SerialName("u") val tiltX: Float, @SerialName("v") val tiltY: Float,
    @SerialName("t") val timestampMs: Long
) {
    init {
        require(abs(x) <= 1e7f && abs(y) <= 1e7f && pressure.isFinite() &&
            pressure >= 0 && tiltX.isFinite() && tiltY.isFinite() && timestampMs >= 0)
    }
    val pos get() = Vec2(x, y)
    fun at(v: Vec2) = copy(x = v.x, y = v.y)
    fun interpolate(other: StrokePoint, f: Float): StrokePoint {
        if (f <= 0f) return this
        if (f >= 1f) return other
        fun mix(a: Float, b: Float) = a * (1f-f) + b * f
        return StrokePoint(mix(x,other.x),mix(y,other.y),mix(pressure,other.pressure),
            mix(tiltX,other.tiltX),mix(tiltY,other.tiltY),
            timestampMs + ((other.timestampMs-timestampMs)*f.toDouble()).roundToLong())
    }
}

@Serializable sealed interface SceneElement {
    val id: String
    val zIndex: Int
    val bounds: Bounds
}
@Serializable @SerialName("s")
data class StrokeElement(
    override val id: String, val brushType: BrushType, val colorArgb: Int, val baseWidth: Float,
    val alpha: Float, val points: List<StrokePoint>, override val zIndex: Int
) : SceneElement {
    init { require(points.isNotEmpty() && baseWidth in .01f..1024f && alpha in 0f..1f) }
    @Transient override val bounds = Bounds(points.minOf { it.x },points.minOf { it.y },
        points.maxOf { it.x },points.maxOf { it.y }).expand(baseWidth * .7f)
}
@Serializable sealed interface BoxElement : SceneElement {
    val colorArgb: Int
    val rotation: Float
}
@Serializable data class ShapeElement(override val id: String, override val bounds: Bounds,
    override val colorArgb: Int, override val zIndex: Int, override val rotation: Float = 0f,
    val kind: String = "rectangle") : BoxElement
@Serializable data class TextElement(override val id: String, override val bounds: Bounds,
    override val colorArgb: Int, override val zIndex: Int, val text: String, override val rotation: Float = 0f) : BoxElement
@Serializable data class ImageElement(override val id: String, override val bounds: Bounds,
    override val colorArgb: Int, override val zIndex: Int, val assetId: String, override val rotation: Float = 0f) : BoxElement
@Serializable data class ExcerptCardElement(override val id: String, override val bounds: Bounds,
    override val colorArgb: Int, override val zIndex: Int, val excerptId: String, override val rotation: Float = 0f) : BoxElement

@Serializable data class PageScene(
    val pageId: String, val width: Float, val height: Float,
    val elements: List<SceneElement> = emptyList(), val schemaVersion: Int = 1
) {
    init {
        require(schemaVersion == 1 && pageId.isNotBlank() && width in 1f..100000f && height in 1f..100000f)
        val ids = HashSet<String>()
        require(elements.all { it.id.isNotBlank() && ids.add(it.id) && (it !is BoxElement || it.rotation.isFinite()) })
    }
}
