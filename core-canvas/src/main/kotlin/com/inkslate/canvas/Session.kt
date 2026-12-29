package com.inkslate.canvas

import java.util.UUID
import kotlin.math.*

enum class Tool { INK, ERASER, LASSO }
data class Preset(val brush: BrushType = BrushType.FOUNTAIN_PEN, val color: Int = 0xff18243a.toInt(), val width: Float = 4f)
data class PenBox(
    val tool: Tool = Tool.INK, val preset: Preset = Preset(), val eraser: EraseMode = EraseMode.STROKE,
    val stylusOnly: Boolean = true, val favorites: List<Preset> = emptyList()
)

private data class Edit(val removed: List<IndexedValue<SceneElement>>, val added: List<IndexedValue<SceneElement>>) {
    fun reversed() = Edit(added,removed)
}

/** Commands retain changed elements and their positions, never snapshots of an entire notebook. */
class CanvasHistory(private val capacity: Int = 100) {
    init { require(capacity > 0) }
    private val past = ArrayDeque<Pair<() -> Unit, () -> Unit>>()
    private val future = ArrayDeque<Pair<() -> Unit, () -> Unit>>()
    val canUndo get() = past.isNotEmpty()
    val canRedo get() = future.isNotEmpty()
    internal fun execute(forward: () -> Unit, backward: () -> Unit) {
        forward()
        past.addLast(forward to backward)
        if (past.size > capacity) past.removeFirst()
        future.clear()
    }
    internal fun undo(): Boolean {
        val command = past.lastOrNull() ?: return false
        command.second()
        future.addLast(past.removeLast())
        return true
    }
    internal fun redo(): Boolean {
        val command = future.lastOrNull() ?: return false
        command.first()
        past.addLast(future.removeLast())
        return true
    }
}

class DocumentPaneSession(
    val documentId: String, initial: PageScene,
    val sessionId: String = UUID.randomUUID().toString(),
    private val dirty: (PageScene) -> Unit = {}
) {
    val pageId = initial.pageId
    val history = CanvasHistory()
    private val index = SpatialIndex().apply { rebuild(initial.elements) }
    private val byId = initial.elements.associateByTo(mutableMapOf()) { it.id }
    var scene = initial
        private set
    var viewport = ViewportTransform()
    var viewportSize: Vec2? = null
    var tools = PenBox()
        @Synchronized set(value) {
            field = value
            if (value.tool != Tool.LASSO) selected = emptySet()
        }
    var selected: Set<String> = emptySet()
        private set

    @Synchronized fun visible(box: Bounds): List<SceneElement> =
        index.queryRect(box).mapNotNull(byId::get).sortedBy { it.zIndex }

    private fun applyEdit(edit: Edit) {
        val next = scene.elements.toMutableList()
        edit.removed.asReversed().forEach { (i,e) -> check(next.removeAt(i) == e) }
        edit.added.forEach { (i,e) -> next.add(i,e) }
        val updated = scene.copy(elements = next)
        edit.removed.forEach { index.remove(it.value.id); byId.remove(it.value.id) }
        edit.added.forEach {
            val e = it.value
            index.insert(e.id,e.bounds)
            byId[e.id] = e
        }
        scene = updated
        selected = selected.intersect(byId.keys)
    }
    private fun record(change: Edit) {
        if (change.removed == change.added) return
        history.execute({ applyEdit(change) }, { applyEdit(change.reversed()) })
        dirty(scene)
    }
    private fun replace(ids: Set<String>, transform: (SceneElement) -> List<SceneElement>) {
        val before = mutableListOf<IndexedValue<SceneElement>>()
        val after = mutableListOf<IndexedValue<SceneElement>>()
        scene.elements.forEachIndexed { i,e ->
            if (e.id in ids) {
                val results = transform(e)
                if (results.singleOrNull() != e) {
                    val slot = i + after.size - before.size
                    before.add(IndexedValue(i,e))
                    results.forEachIndexed { j, item -> after.add(IndexedValue(slot+j,item)) }
                }
            }
        }
        record(Edit(before,after))
    }
    @Synchronized fun add(e: SceneElement) {
        require(e.id !in byId)
        record(Edit(emptyList(),listOf(IndexedValue(scene.elements.size,e))))
    }
    @Synchronized fun erase(path: List<Vec2>, radius: Float, mode: EraseMode) {
        if (path.isEmpty()) return
        val sweep = Eraser.Sweep(path,radius)
        replace(sweep.candidates(index)) { if (it is StrokeElement) Eraser.erase(it,sweep,mode) else listOf(it) }
    }
    @Synchronized fun lasso(polygon: List<Vec2>) {
        selected = index.queryPolygon(polygon).filterTo(mutableSetOf()) { id ->
            val item = byId.getValue(id)
            item !is StrokeElement || intersectsPolygon(item.points.map { it.pos },polygon)
        }
    }
    @Synchronized fun selectionBounds() = selected.takeIf { it.isNotEmpty() }?.let { ids ->
        Bounds.of(ids.flatMap { byId.getValue(it).bounds.corners })
    }
    @Synchronized fun clearSelection() { selected = emptySet() }
    @Synchronized fun deleteSelection() = replace(selected) { emptyList() }

    private fun SceneElement.atLayer(layer: Int): SceneElement = when (this) {
        is StrokeElement -> copy(zIndex=layer)
        is ShapeElement -> copy(zIndex=layer)
        is TextElement -> copy(zIndex=layer)
        is ImageElement -> copy(zIndex=layer)
        is ExcerptCardElement -> copy(zIndex=layer)
    }
    @Synchronized fun transform(
        delta: Vec2 = Vec2(0f,0f), scale: Float = 1f, radians: Float = 0f,
        color: Int? = null, duplicate: Boolean = false
    ) {
        val center = selectionBounds()?.center ?: return
        require(scale in .05f..20f && radians.isFinite())
        fun move(p: Vec2): Vec2 {
            val v = (p-center)*scale
            return center + v*cos(radians) + v.normal()*sin(radians) + delta
        }
        fun changed(e: SceneElement): SceneElement {
            val id = if (duplicate) UUID.randomUUID().toString() else e.id
            if (e is StrokeElement) return e.copy(id = id, colorArgb = color ?: e.colorArgb,
                baseWidth = (e.baseWidth*scale).coerceIn(.01f,1024f), points = e.points.map { it.at(move(it.pos)) })
            e as BoxElement
            val box = Bounds.of(e.bounds.corners.map(::move))
            val tint = color ?: e.colorArgb
            val angle = e.rotation+radians
            return when (e) {
                is ShapeElement -> e.copy(id=id,bounds=box,colorArgb=tint,rotation=angle)
                is TextElement -> e.copy(id=id,bounds=box,colorArgb=tint,rotation=angle)
                is ImageElement -> e.copy(id=id,bounds=box,colorArgb=tint,rotation=angle)
                is ExcerptCardElement -> e.copy(id=id,bounds=box,colorArgb=tint,rotation=angle)
            }
        }
        if (duplicate) {
            // Stable sorting preserves the original list order when split pieces share a layer.
            val sources = scene.elements.filter { it.id in selected }.sortedBy { it.zIndex }
            val maxZ = scene.elements.maxOf { it.zIndex }
            val compact = maxZ >= Int.MAX_VALUE - sources.size
            val originals = if (compact) scene.elements.withIndex().toList() else emptyList()
            val rebased = originals.sortedBy { it.value.zIndex }.mapIndexed { layer,item ->
                IndexedValue(item.index,item.value.atLayer(layer))
            }.sortedBy { it.index }
            val top = if (compact) scene.elements.lastIndex else maxZ
            val copies = sources.mapIndexed { i,e ->
                IndexedValue(scene.elements.size+i,changed(e).atLayer(top+1+i))
            }
            record(Edit(originals,rebased+copies))
            selected = copies.mapTo(mutableSetOf()) { it.value.id }
        } else replace(selected) { listOf(changed(it)) }
    }
    @Synchronized fun undo() { if (history.undo()) { selected = emptySet(); dirty(scene) } }
    @Synchronized fun redo() { if (history.redo()) { selected = emptySet(); dirty(scene) } }
}
