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

data class ViewportTransform(
    val scale: Float = 1f, val offset: Vec2 = Vec2(0f,0f),
    private val extended: Boolean = false
) {
    init { require(if (extended) scale in 1e-8f..48f else scale in MIN..MAX) }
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
@Serializable enum class BackgroundMode { FILL, FIT }
@Serializable enum class BrushType { FOUNTAIN_PEN, BALLPOINT, HIGHLIGHTER, DASHED, LASER }

const val WORLD_LIMIT = 1e7f

@Serializable
data class StrokePoint(
    val x: Float, val y: Float, @SerialName("p") val pressure: Float,
    @SerialName("u") val tiltX: Float, @SerialName("v") val tiltY: Float,
    @SerialName("t") val timestampMs: Long
) {
    init {
        require(abs(x) <= WORLD_LIMIT && abs(y) <= WORLD_LIMIT && pressure.isFinite() &&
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
    val alpha: Float, val points: List<StrokePoint>, override val zIndex: Int,
    val underlay: Boolean = brushType == BrushType.HIGHLIGHTER
) : SceneElement {
    init { require(points.isNotEmpty() && baseWidth in .01f..1024f && alpha in 0f..1f) }
    @Transient override val bounds = Bounds(points.minOf { it.x },points.minOf { it.y },
        points.maxOf { it.x },points.maxOf { it.y }).expand(baseWidth * .7f)
}
@Serializable sealed interface BoxElement : SceneElement {
    val colorArgb: Int
    /** M1/M2 stored radians. Keep this unit and the wire names unchanged. */
    val rotation: Float
    val rotationDeg get() = Math.toDegrees(rotation.toDouble()).toFloat()
    val frame: Bounds get() = bounds
    val x get() = frame.l
    val y get() = frame.t
    val width get() = frame.width
    val height get() = frame.height
}

@Serializable data class ShapeElement(
    override val id: String, @SerialName("bounds") override val frame: Bounds,
    override val colorArgb: Int, override val zIndex: Int, override val rotation: Float = 0f,
    val kind: String = "rectangle", val geometry: ShapeGeometry? = null,
    val brushType: BrushType = BrushType.BALLPOINT, val lineWidth: Float = 2f, val alpha: Float = 1f
) : BoxElement {
    init { require(lineWidth in .01f..1024f && alpha in 0f..1f) }
    @Transient val figure = geometry ?: ShapeGeometry(ShapeKind.RECTANGLE, frame.corners.map {
        frame.center + (it-frame.center).rotate(rotation)
    })
    @Transient override val bounds = figure.bounds.expand(lineWidth/2)
}

fun ShapeGeometry.element(id: String, pen: Preset, alpha: Float, zIndex: Int) =
    ShapeElement(id, bounds, pen.color, zIndex, kind=kind.name, geometry=this,
        brushType=pen.brush, lineWidth=pen.width, alpha=alpha)

@Serializable enum class TextAlignment { LEFT, CENTER, RIGHT }
@Serializable enum class NoteFill { TRANSPARENT, BUTTER, MINT, SKY, ROSE }

// Omit default card fields even when PageCodec encodes defaults, so an untouched v1
// text box retains both its old appearance and its original CBOR representation.
@OptIn(ExperimentalSerializationApi::class)
@Serializable data class TextElement(
    override val id: String, @SerialName("bounds") override val frame: Bounds,
    override val colorArgb: Int, override val zIndex: Int,
    @SerialName("text") val markdownText: String, override val rotation: Float = 0f,
    val fontSize: Float = 20f,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val alignment: TextAlignment = TextAlignment.LEFT,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val fill: NoteFill = NoteFill.TRANSPARENT,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val border: Boolean = false
) : BoxElement {
    init { require(fontSize in .1f..2048f) }
    @Transient override val bounds = Bounds.of(frame.corners.map { toWorld(it) })
}

@Serializable data class ImageElement(
    override val id: String, @SerialName("bounds") override val frame: Bounds,
    override val colorArgb: Int, override val zIndex: Int,
    @SerialName("assetId") val assetName: String, override val rotation: Float = 0f,
    val cropRect: Bounds? = null, val cropPolygon: List<Vec2>? = null
) : BoxElement {
    init {
        require(cropRect == null || cropPolygon == null)
        if (cropPolygon != null) require(cropPolygon.size in 3..4096)
        if (cropRect != null) require(cropRect.width > 0f && cropRect.height > 0f)
        require(mask.all { it.x in 0f..1f && it.y in 0f..1f })
    }
    val mask get() = cropPolygon ?: (cropRect ?: Bounds(0f,0f,1f,1f)).corners
    @Transient val outline = mask.map { toWorld(Vec2(x+width*it.x,y+height*it.y)) }
    @Transient override val bounds = Bounds.of(outline)
    fun normalized(world: Vec2): Vec2 {
        val p = toLocal(world)
        return Vec2(((p.x-x)/width.coerceAtLeast(.001f)).coerceIn(0f,1f),
            ((p.y-y)/height.coerceAtLeast(.001f)).coerceIn(0f,1f))
    }
}

fun BoxElement.toWorld(point: Vec2) = frame.center+(point-frame.center).rotate(rotation)
fun BoxElement.toLocal(world: Vec2) = frame.center+(world-frame.center).rotate(-rotation)

@Serializable enum class TapeStyle { SOLID, STRIPED }

/** Stored in the same local frame / page radians as the other editable boxes.
 * Revealing the answer never mutates the opaque pigment or the content below it. */
@Serializable @SerialName("tape")
data class TapeElement(
    override val id: String, @SerialName("bounds") override val frame: Bounds,
    override val colorArgb: Int, override val zIndex: Int, override val rotation: Float = 0f,
    val style: TapeStyle = TapeStyle.SOLID, val revealed: Boolean = false
) : BoxElement {
    init {
        require(colorArgb ushr 24 == 255)
        require(validFrame(frame,rotation))
    }
    @Transient override val bounds = Bounds.of(handles())

    companion object {
        internal fun validFrame(box: Bounds,angle: Float) = angle.isFinite() &&
            box.width in 0f..WORLD_LIMIT*3 && box.height in 0f..WORLD_LIMIT*3 &&
            box.width > 0f && box.height > 0f &&
            box.corners.all { (box.center+(it-box.center).rotate(angle)).writable() }

        fun between(id: String,start: Vec2,tip: Vec2,width: Float,color: Int,
                    layer: Int,style: TapeStyle): TapeElement? {
            if (!start.writable() || !tip.writable() || !width.isFinite() || width <= 0f) return null
            val end = stripEnd(start,tip)
            val mid = (start+end)*.5f
            // A right-to-left horizontal strip has its handle above, too.
            val axis = if (end.x < start.x) start-end else end-start
            val half = axis.length()*.5f
            val angle = atan2(axis.y,axis.x)
            val box = Bounds(mid.x-half,mid.y-width/2,mid.x+half,mid.y+width/2)
            if (!validFrame(box,angle)) return null
            return TapeElement(id,box,color or 0xff000000.toInt(),layer,angle,style)
        }
    }
}

fun BoxElement.hit(world: Vec2, slop: Float = 0f): Boolean = when (this) {
    is ImageElement -> inside(world,outline)
    is ShapeElement -> figure.paths().any { line ->
        line.zipWithNext().any { (a,b) -> world.distanceToLine(a,b) <= lineWidth/2 + slop }
    }
    else -> toLocal(world) in frame
}

const val EXCERPT_NOTE_LIMIT = 500

/** Count Unicode scalar values, never split a surrogate pair at the editor limit. */
fun String.excerptNotePrefix(): String {
    var index = 0
    var remaining = EXCERPT_NOTE_LIMIT
    while (index < length && remaining-- > 0) {
        val point = codePointAt(index)
        if (point in 0xd800..0xdfff || point == 0) break
        index += Character.charCount(point)
    }
    return substring(0,index)
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable data class ExcerptCardElement(
    override val id: String, @SerialName("bounds") override val frame: Bounds,
    override val colorArgb: Int, override val zIndex: Int, val excerptId: String,
    override val rotation: Float = 0f, val assetName: String = "", val sourceTitle: String = "",
    val sourceDocId: String = "", val sourcePageIndex: Int = 0,
    val normalizedRect: Bounds = Bounds(0f,0f,1f,1f), val createdAt: Long = 0,
    // Only an imported detached screenshot can carry a snapshot. Linked notes live in Room.
    @EncodeDefault(EncodeDefault.Mode.NEVER) val detachedNote: String = ""
) : BoxElement {
    init {
        require(detachedNote.isEmpty() || (sourceDocId.isEmpty() && detachedNote == detachedNote.excerptNotePrefix()))
        require(sourcePageIndex >= 0 && normalizedRect.width > 0 && normalizedRect.height > 0)
        require(normalizedRect.corners.all { it.x in 0f..1f && it.y in 0f..1f })
    }
    @Transient override val bounds = Bounds.of(frame.corners.map { toWorld(it) })
    val caption get() = sourceTitle.take(60) + "  ·  P." + (sourcePageIndex+1)
    fun asImage() = ImageElement(id,frame,colorArgb,zIndex,assetName,rotation)
}

@Serializable data class PageScene(
    val pageId: String, val width: Float, val height: Float,
    val elements: List<SceneElement> = emptyList(), val schemaVersion: Int = 1
) {
    init {
        require(schemaVersion == 1 && pageId.isNotBlank() && width in 1f..100000f && height in 1f..100000f)
        val ids = HashSet<String>()
        require(elements.all { it.id.isNotBlank() && ids.add(it.id) && (it !is BoxElement || it.rotation.isFinite()) })
    }
    @Transient val cards = elements.filterIsInstance<ExcerptCardElement>()
    @Transient val tapes = elements.filterIsInstance<TapeElement>()
    @Transient val images = elements.filterIsInstance<ImageElement>() +
        cards.filter { it.assetName.isNotEmpty() }.map { it.asImage() }
}
