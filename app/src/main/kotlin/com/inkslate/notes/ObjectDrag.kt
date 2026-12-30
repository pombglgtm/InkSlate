package com.inkslate.notes

import com.inkslate.canvas.*
import kotlin.math.*

internal const val TURN_GAP_DP = 36f

internal fun SelectionFrame.hitTurn(point: Vec2,unit: Float) =
    (handle(TURN_GAP_DP*unit)-point).length() <= 18f*unit

/** The source objects, pivot and down vector stay fixed across zero and multiple turns. */
internal class RotationDrag(
    private val original: SelectionFrame,private val down: Vec2,pane: DocumentPaneSession
) {
    private val bounds = checkNotNull(pane.selectionBounds(includeMasked=true))
    private val elements = pane.selectedElements()
    private val ids = pane.selected
    var pose = original
        private set

    fun append(p: Vec2) {
        val target = original.target(down,p) ?: return
        pose = original.turnTo(target,bounds) ?: pose
    }

    fun preview() = Preview.Rotate(elements,ids,original,pose)
}

internal fun ImageElement.cropHandles(): List<Vec2> {
    val rect = cropRect ?: Bounds(0f,0f,1f,1f)
    val corners = rect.corners
    return (corners+corners.indices.map { i -> (corners[i]+corners[(i+1)%4])*.5f })
        .map { toWorld(Vec2(x+it.x*width,y+it.y*height)) }
}

/** A pointer stream owns an immutable starting element. Previews never mutate the page. */
internal class ObjectDrag private constructor(
    val start: BoxElement, val crop: CropMode?, private val handle: Int, private val offset: Vec2,
    private val down: Vec2
) {
    private val polygon = mutableListOf<Vec2>()
    private var skip = 1
    private var n = 0

    fun append(p: Vec2) {
        if (crop != CropMode.FREEHAND || n++ % skip != 0) return
        val v = (start as ImageElement).normalized(p)
        if (polygon.lastOrNull()?.let { (it-v).length()<.001f } == true) return
        if (polygon.size == 4096) {
            val reduced = polygon.filterIndexed { i,_ -> i%2 == 0 }
            polygon.clear()
            polygon.addAll(reduced)
            skip *= 2
        }
        polygon.add(v)
    }

    fun outline() = if (crop == CropMode.FREEHAND) polygon.map {
        start.toWorld(Vec2(start.x+start.width*it.x,start.y+start.height*it.y))
    } else emptyList()

    fun result(p: Vec2): BoxElement {
        if (crop != CropMode.FREEHAND && p == down) return start
        if (crop == null) return start.resized(handle,p+offset)
        val image = start as ImageElement
        if (crop == CropMode.FREEHAND) {
            if (polygon.size < 3) return image
            val b = Bounds.of(polygon)
            if (b.width < .005f || b.height < .005f || !hasInterior(b)) return image
            return image.copy(cropRect=null,cropPolygon=polygon.toList())
        }
        val v = image.normalized(p+offset)
        val b = image.cropRect ?: Bounds(0f,0f,1f,1f)
        val rect = Bounds(
            if (handle in listOf(0,3,7)) min(v.x,max(0f,b.r-.005f)) else b.l,
            if (handle in listOf(0,1,4)) min(v.y,max(0f,b.b-.005f)) else b.t,
            if (handle in listOf(1,2,5)) max(v.x,min(1f,b.l+.005f)) else b.r,
            if (handle in listOf(2,3,6)) max(v.y,min(1f,b.t+.005f)) else b.b)
        return image.copy(cropRect=rect,cropPolygon=null)
    }

    // Test pairs of intersections as EVEN_ODD does, not the signed shoelace area:
    // a figure eight has cancelling orientations but two visible lobes. The test
    // runs once on UP, with bounded work even for a completely retraced curve.
    private fun hasInterior(b: Bounds): Boolean {
        val hits = DoubleArray(polygon.size)
        for (row in 0 until 64) {
            val y = b.t+(row+.5)*b.height/64
            var count = 0
            var a = polygon.last()
            for (z in polygon) {
                if ((a.y>y) != (z.y>y)) hits[count++] =
                    a.x+(y-a.y)*(z.x.toDouble()-a.x)/(z.y.toDouble()-a.y)
                a = z
            }
            hits.sort(0,count)
            for (i in 1 until count step 2)
                if (hits[i]-hits[i-1] > .00001) return true
        }
        return false
    }

    companion object {
        fun at(item: BoxElement,point: Vec2,radius: Float,mode: CropMode?): ObjectDrag? {
            if (item is ImageElement && mode == CropMode.FREEHAND) {
                if (item.toLocal(point) !in item.frame) return null
                return ObjectDrag(item,mode,-1,Vec2(0f,0f),point)
            }
            val crop = mode.takeIf { item is ImageElement }
            val nodes = if (item is ImageElement && crop != null) item.cropHandles() else item.handles()
            val i = nodes.indices.minBy { (nodes[it]-point).length() }
            val offset = nodes[i]-point
            if (offset.length() <= radius) return ObjectDrag(item,crop,i,offset,point)
            if (crop != CropMode.RECTANGLE) return null
            // The whole rotated side is a drag target, even between its visible grips.
            fun distance(side: Int) = point.distanceToLine(nodes[side],nodes[(side+1)%4])
            val side = (0..3).minBy(::distance)
            return if (distance(side) <= radius)
                ObjectDrag(item,crop,4+side,nodes[4+side]-point,point) else null
        }
    }
}
