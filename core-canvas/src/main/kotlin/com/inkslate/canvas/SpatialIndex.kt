package com.inkslate.canvas

import kotlin.math.*

private fun cross(a: Vec2,b: Vec2) = a.x*b.y - a.y*b.x
private fun onEdge(p: Vec2,a: Vec2,b: Vec2) =
    abs(cross(b-a,p-a)) < .0001f && (p-a).dot(p-b) <= 0f

fun inside(p: Vec2, polygon: List<Vec2>): Boolean {
    var hit = false
    polygon.forEachIndexed { i,a ->
        val b = polygon[(i+1)%polygon.size]
        if (onEdge(p,a,b)) return true
        if ((a.y > p.y) != (b.y > p.y) && p.x < a.x+(b.x-a.x)*(p.y-a.y)/(b.y-a.y)) hit = !hit
    }
    return hit
}

fun intersectsPolygon(line: List<Vec2>, polygon: List<Vec2>): Boolean {
    if (polygon.size < 3 || line.isEmpty()) return false
    if (inside(line.first(),polygon)) return true
    for (i in 1..line.lastIndex) {
        val a = line[i-1]
        val b = line[i]
        polygon.forEachIndexed { j,c ->
            val d = polygon[(j+1)%polygon.size]
            if (onEdge(a,c,d) || onEdge(b,c,d) || onEdge(c,a,b) || onEdge(d,a,b)) return true
            if (cross(b-a,c-a)*cross(b-a,d-a) < 0 && cross(d-c,a-c)*cross(d-c,b-c) < 0) return true
        }
    }
    return false
}

/** Large objects live in a spill set so a single wide bounding box cannot flood the grid. */
class SpatialIndex(private val cell: Float = 96f) {
    init { require(cell.isFinite() && cell > 0f) }
    private val boxes = mutableMapOf<String, Bounds>()
    private val cells = mutableMapOf<Long,MutableSet<String>>()
    private val large = mutableSetOf<String>()
    private fun visit(box: Bounds, action: (Long)->Unit): Boolean {
        fun coord(v: Float) = floor(v/cell).toInt()
        val x = coord(box.l)..coord(box.r)
        val y = coord(box.t)..coord(box.b)
        if (x.last.toLong()-x.first > 63 || y.last.toLong()-y.first > 63) return false
        for (i in x) for (j in y) action((i.toLong() shl 32) xor (j.toLong() and 0xffffffffL))
        return true
    }
    fun insert(id: String, box: Bounds) {
        require(id !in boxes)
        boxes[id] = box
        if (!visit(box) { cells.getOrPut(it) { mutableSetOf() }.add(id) }) large.add(id)
    }
    fun remove(id: String) {
        val box = boxes.remove(id) ?: return
        if (!large.remove(id)) visit(box) { key ->
            cells[key]?.let { it.remove(id); if (it.isEmpty()) cells.remove(key) }
        }
    }
    fun update(id: String,box: Bounds) { remove(id); insert(id,box) }
    fun rebuild(elements: Iterable<SceneElement>) {
        boxes.clear(); cells.clear(); large.clear()
        elements.forEach { insert(it.id,it.bounds) }
    }
    fun queryRect(box: Bounds): Set<String> {
        val hits = large.toMutableSet()
        if (!visit(box) { cells[it]?.let(hits::addAll) }) hits.addAll(boxes.keys)
        return hits.filterTo(mutableSetOf()) { boxes.getValue(it).intersects(box) }
    }
    fun queryCircle(center: Vec2,radius: Float): Set<String> {
        require(radius >= 0f)
        return queryRect(Bounds.of(listOf(center)).expand(radius)).filterTo(mutableSetOf()) {
            boxes.getValue(it).distance(center) <= radius
        }
    }
    fun queryPolygon(poly: List<Vec2>): Set<String> {
        if (poly.size < 3) return emptySet()
        return queryRect(Bounds.of(poly)).filterTo(mutableSetOf()) {
            val box = boxes.getValue(it)
            poly.first() in box || intersectsPolygon(box.corners + box.corners.first(),poly)
        }
    }
}
