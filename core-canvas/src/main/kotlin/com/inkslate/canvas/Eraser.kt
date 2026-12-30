package com.inkslate.canvas

import java.util.UUID
import kotlin.math.*

enum class EraseMode { STROKE, PRECISION_SPLIT }

object Eraser {
    // World-space radius. A gesture and its guide share this exact value at every scale.
    const val MIN_RADIUS = 2f
    const val SMALL = 6f
    const val MEDIUM = 13f
    const val LARGE = 28f
    const val MAX_RADIUS = 64f

    internal class Contact(val end: Vec2,start: Vec2,radius: Float) {
        val bounds = Bounds(min(start.x,end.x),min(start.y,end.y),
            max(start.x,end.x),max(start.y,end.y)).expand(radius)
        val span = (start-end).length()
        val axis = if (span > .00001f) (start-end)*(1f/span) else null
    }

    // Build once per gesture, independent of the number of strokes it crosses.
    internal class Sweep(path: List<Vec2>,val radius: Float,val highlighterOnly: Boolean = false) {
        init { require(radius.isFinite() && radius > 0f) }
        private val contacts = path.mapIndexed { i,p -> Contact(p,path[max(i-1,0)],radius) }
        private val cells = if (contacts.size <= 16) null else SpatialIndex().apply {
            contacts.forEachIndexed { i,c -> insert(i.toString(),c.bounds) }
        }
        fun candidates(index: SpatialIndex): Set<String> {
            if (contacts.size == 1) return index.queryCircle(contacts.first().end,radius)
            return buildSet {
                for (chunk in contacts.chunked(12)) {
                    val box = Bounds(chunk.minOf { it.bounds.l },chunk.minOf { it.bounds.t },
                        chunk.maxOf { it.bounds.r },chunk.maxOf { it.bounds.b })
                    addAll(index.queryRect(box))
                }
            }
        }
        fun near(box: Bounds): List<Contact> =
            cells?.queryRect(box)?.map { contacts[it.toInt()] } ?: contacts.filter { it.bounds.intersects(box) }
    }

    // Intersect A+tD with each end disk and the rectangle connecting them.
    // Working in parameter space also catches fast swipes between samples.
    private fun cuts(a: Vec2, d: Vec2, contacts: List<Contact>, radius: Float): List<Pair<Float,Float>> {
        val ranges = mutableListOf<Pair<Float,Float>>()
        fun add(lo: Float, hi: Float) {
            if (lo <= hi && hi >= 0f && lo <= 1f) ranges.add(max(0f,lo) to min(1f,hi))
        }
        val length = d.length()
        val dir = if (length > 0) d*(1f/length) else Vec2(0f,0f)
        for (contact in contacts) {
            val v = contact.end-a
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
            val unit = contact.axis ?: continue
            var lo = 0f
            var hi = 1f
            fun slab(n: Vec2,start: Float,end: Float) {
                val speed = d.dot(n)
                val origin = -v.dot(n)
                if (abs(speed) < .000001f) {
                    if (origin !in start..end) hi = -1f
                } else {
                    val p = (start-origin)/speed
                    val q = (end-origin)/speed
                    lo = max(lo,min(p,q))
                    hi = min(hi,max(p,q))
                }
            }
            slab(unit,0f,contact.span)
            slab(unit.normal(),-radius,radius)
            add(lo,hi)
        }
        return ranges.sortedBy { it.first }
    }

    fun erase(s: StrokeElement,path: List<Vec2>,radius: Float,mode: EraseMode,highlighterOnly: Boolean = false) =
        erase(s,Sweep(path,radius,highlighterOnly),mode)

    /** A miss keeps the editable figure. A split leaves ordinary ink segments, so a
     * later endpoint edit can never recreate an erased part of a closed contour. */
    internal fun erase(shape: ShapeElement,sweep: Sweep,mode: EraseMode): List<SceneElement> {
        if (sweep.highlighterOnly) return listOf(shape)
        val fragments = mutableListOf<StrokeElement>()
        var hit = false
        for (line in shape.figure.paths()) {
            if (line.any { !it.writable() }) return listOf(shape)
            val pen = if (shape.brushType == BrushType.DASHED) BrushType.DASHED else BrushType.BALLPOINT
            val stroke = StrokeElement(UUID.randomUUID().toString(),pen,shape.colorArgb,shape.lineWidth,
                shape.alpha,line.map { StrokePoint(it.x,it.y,.5f,0f,0f,0) },shape.zIndex)
            val pieces = erase(stroke,sweep,mode)
            if (pieces.singleOrNull() !== stroke) {
                if (mode == EraseMode.STROKE) return emptyList()
                hit = true
            }
            fragments.addAll(pieces)
        }
        if (!hit) return listOf(shape)
        // Repeated vertices keep polygon corners sharp through the quadratic ink smoother.
        return fragments.map { s ->
            if (shape.figure.round || s.points.size < 3) s
            else s.copy(points=s.points.flatMap { p -> List(4) { p } })
        }
    }

    internal fun erase(s: StrokeElement,sweep: Sweep,mode: EraseMode): List<StrokeElement> {
        if (sweep.highlighterOnly && s.brushType != BrushType.HIGHLIGHTER) return listOf(s)
        val nearby = sweep.near(s.bounds)
        if (nearby.isEmpty()) return listOf(s)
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
            val nib = max(Brush.width(s,a),Brush.width(s,b))/2
            val contacts = if (nearby.size <= 24) nearby else sweep.near(
                Bounds(min(a.x,b.x),min(a.y,b.y),max(a.x,b.x),max(a.y,b.y)).expand(nib)
            )
            val intervals = cuts(a.pos,b.pos-a.pos,contacts,sweep.radius+nib)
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
