package com.inkslate.notes

import com.inkslate.canvas.*
import kotlin.math.*

/** Shared input to the Android Path builder for the front preview and the committed page. */
internal sealed interface InkPath {
    data class Dot(val center: Vec2,val radius: Float) : InkPath
    data class Line(val vertices: List<Vec2>,val closed: Boolean) : InkPath
}

internal fun Preset.path(part: Brush.Part): InkPath {
    val points = part.samples
    val p = points.first()
    if (part.before == null && part.after == null && points.all { it.x == p.x && it.y == p.y })
        return InkPath.Dot(p.pos,Brush.width(brush,width,p)/2)
    return if (brush == BrushType.FOUNTAIN_PEN) InkPath.Line(Brush.ribbon(width,part),true)
    else InkPath.Line(points.map { it.pos },false)
}

/** A render command contains values only. In particular it cannot observe a later UI edit. */
internal data class Segment(
    val gesture: Long, val transform: ViewportTransform, val width: Float, val height: Float,
    val preview: Preview, val dark: Boolean, val infinite: Boolean = false, val images: SceneImages? = null,
    val density: Float = 1f, val dimClip: Bounds? = null
)

internal data class FrontPlan(
    val dirty: Bounds, val parts: List<Brush.Part> = emptyList(), val selection: Bounds? = null
)

private fun Bounds.union(other: Bounds?) = if (other == null) this else
    Bounds(min(l,other.l),min(t,other.t),max(r,other.r),max(b,other.b))

private fun Bounds.snapOut(tr: ViewportTransform): Bounds {
    val a = tr.screen(Vec2(l,t))
    val z = tr.screen(Vec2(r,b))
    val start = tr.world(Vec2(floor(a.x),floor(a.y)))
    val end = tr.world(Vec2(ceil(z.x),ceil(z.y)))
    return Bounds(start.x,start.y,end.x,end.y)
}

/**
 * Only the generation number crosses threads. A cancelled packet cannot populate the next
 * gesture's window. AndroidX clears the front surface on cancel and after a commit.
 */
internal class FrontGeometry {
    @Volatile private var active: Long? = null
    private var stroke: Trail? = null

    fun begin(id: Long) { active = id }
    fun end() { active = null }

    // Called exclusively on the renderer thread, like plan().
    fun dropFinished() {
        if (stroke?.id != active) stroke = null
    }

    fun plan(packet: Segment): FrontPlan? {
        if (packet.gesture != active || packet.preview !is Preview.Trace) return null
        val current = stroke?.takeIf { it.id == packet.gesture }
            ?: Trail(packet.gesture).also { stroke = it }
        return current.advance(packet).takeIf { packet.gesture == active }
    }

    private class Trail(val id: Long) {
        private val window = ArrayDeque<StrokePoint>()
        private val fixed = mutableListOf<Brush.Part>()
        private val index = SpatialIndex()
        private var firstSpan = 1
        private var consumed = 0
        private var previous: Bounds? = null
        private var realBounds: Bounds? = null

        fun advance(packet: Segment): FrontPlan? {
            val tr = packet.transform
            val preview = packet.preview as? Preview.Trace ?: return null
            val style = preview.style
            val translucent = style.alpha < 1f || (style.pen.color ushr 24) < 255 ||
                style.pen.brush == BrushType.DASHED // uninterrupted phase through incremental blocks
            // Round joins, both cap types and the widest pressure/tilt ribbon fit within 0.7w.
            val margin = style.pen.width*.7f + 3f/tr.scale
            fun bounds(p: List<StrokePoint>) =
                Bounds(p.minOf { it.x },p.minOf { it.y },p.maxOf { it.x },p.maxOf { it.y }).expand(margin)

            if (preview.batch.sequence <= consumed) return null
            val updates = preview.batch.after(consumed)
            if (window.isEmpty() && updates.isEmpty()) return null
            consumed = preview.batch.sequence
            if (updates.isNotEmpty())
                realBounds = bounds(updates).union(realBounds)

            var damage = previous
            for (point in updates) {
                window.addLast(point)
                // The following span fixes the final tangent. Keep three raw predecessors
                // so the first tangent in the next window sees exactly the same filter inputs.
                if (window.size >= firstSpan + BLOCK + 3) {
                    val block = Brush.part(window,firstSpan,firstSpan+BLOCK-1)
                    if (!translucent) {
                        val box = bounds(block.samples)
                        index.insert(fixed.size.toString(),box)
                        damage = box.union(damage)
                    }
                    fixed.add(block)
                    repeat(firstSpan+BLOCK-3) { window.removeFirst() }
                    firstSpan = 3
                }
            }
            // Never promote a prediction to a fixed block or carry it into a later window.
            val raw = preview.prediction?.let { window + it } ?: window
            val tail = Brush.part(raw,firstSpan)
            if (translucent) {
                // Redraw the entire active path in ONE paint operation after clearing its union.
                // Self crossings, a replaced dot and the forecast cannot compound alpha.
                val current = checkNotNull(realBounds).union(preview.prediction?.let { bounds(listOf(it)) })
                val dirty = current.union(previous).snapOut(tr)
                previous = current
                return FrontPlan(dirty,listOf(join(fixed.indices,tail)))
            }
            val tailBox = bounds(tail.samples)
            val dirty = tailBox.union(damage).snapOut(tr)
            previous = tailBox
            // Restore any earlier pass through the dirty rect, including self intersections.
            val hits = index.queryRect(dirty).map { it.toInt() }.sorted()
            val parts = mutableListOf<Brush.Part>()
            var first = hits.firstOrNull() ?: fixed.size
            var last = first
            for (hit in hits) {
                if (hit > last+1) {
                    parts.add(join(first..last,null))
                    first = hit
                }
                last = hit
            }
            if (last < fixed.lastIndex) {
                parts.add(join(first..last,null))
                parts.add(tail)
            } else parts.add(join(first until fixed.size,tail))
            return FrontPlan(dirty,parts)
        }

        private fun join(indices: IntRange,tail: Brush.Part?): Brush.Part {
            if (indices.isEmpty()) return checkNotNull(tail)
            val first = fixed[indices.first]
            if (indices.first == indices.last && tail == null) return first
            val points = ArrayList(first.samples)
            fun append(part: Brush.Part) {
                // Adjacent spans share one sample. No interior caps or artificial joins.
                points.addAll(part.samples.subList(1,part.samples.size))
            }
            for (i in indices.first+1..indices.last) append(fixed[i])
            if (tail != null) append(tail)
            val last = tail ?: fixed[indices.last]
            return Brush.Part(points,first.before,last.after)
        }

        private companion object { const val BLOCK = 8 }
    }
}

/** Damage for a moved selection in the View, independent of the incremental ink trail. */
internal class SelectionGeometry {
    private var active: Long? = null
    private var previous: Bounds? = null
    private var sequence = 0

    fun begin(id: Long) {
        active = id
        previous = null
        sequence = 0
    }
    fun end() { active = null }
    fun plan(packet: Segment): FrontPlan? {
        val drag = packet.preview as? Preview.Drag ?: return null
        if (packet.gesture != active || drag.sequence <= sequence) return null
        sequence = drag.sequence
        val unit = packet.density/packet.transform.scale
        val grip = drag.pose?.let { Bounds.of(it.corners+it.handle(TURN_GAP_DP*unit)).expand(12f*unit) }
        val current = drag.bounds.expand(4f/packet.transform.scale).union(grip)
        val dirty = current.union(previous).snapOut(packet.transform)
        previous = current
        return FrontPlan(dirty,selection=drag.bounds)
    }
}
