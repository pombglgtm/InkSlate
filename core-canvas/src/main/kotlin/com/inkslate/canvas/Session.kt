package com.inkslate.canvas

import java.util.UUID
import kotlin.math.*

enum class Tool { INK, ERASER, LASSO, TAPE }
data class Preset(val brush: BrushType = BrushType.FOUNTAIN_PEN, val color: Int = 0xff18243a.toInt(),
                  val width: Float = 4f, val markerOpacity: Float = .38f)
data class PenBox(
    val tool: Tool = Tool.INK, val preset: Preset = Preset(), val eraser: EraseMode = EraseMode.STROKE,
    val stylusOnly: Boolean = true, val favorites: List<Preset> = emptyList(),
    val eraserRadius: Float = Eraser.MEDIUM, val highlighterOnly: Boolean = false
) {
    init { require(eraserRadius in Eraser.MIN_RADIUS..Eraser.MAX_RADIUS) }
}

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
    @Volatile var scene = initial
        private set
    // Each page session follows its owning editor's reading mode, never a shared default.
    var continuous = true
    var viewport = ViewportTransform()
    var viewportSize: Vec2? = null
    var tools = PenBox()
        @Synchronized set(value) {
            field = value
            if (value.tool != Tool.LASSO) selected = emptySet()
        }
    private var oriented: SelectionFrame? = null
    var selected: Set<String> = emptySet()
        private set(value) {
            field = value
            oriented = null
        }

    @Synchronized fun visible(box: Bounds): List<SceneElement> =
        index.queryRect(box).mapNotNull(byId::get).sortedWith(sceneOrder)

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
    @Synchronized fun erase(path: List<Vec2>, radius: Float, mode: EraseMode,
                            highlighterOnly: Boolean = tools.highlighterOnly) {
        if (path.isEmpty()) return
        val sweep = Eraser.Sweep(path,radius,highlighterOnly)
        replace(sweep.candidates(index)) {
            when (it) {
                is StrokeElement -> Eraser.erase(it,sweep,mode)
                is ShapeElement -> Eraser.erase(it,sweep,mode)
                else -> listOf(it)
            }
        }
    }
    /** Only a real crossing may consume the gesture. The sweep intersects individual
     * segments and shape contours, never the bounding box or unrelated objects. */
    @Synchronized fun eraseScribble(points: List<StrokePoint>, unit: Float, nibWidth: Float): Boolean {
        val scrub = ScribbleDetector.recognizedPath(points,unit) ?: return false
        val before = scene
        erase(scrub.map { it.pos },min(nibWidth*.5f,2f*unit),EraseMode.STROKE,highlighterOnly=false)
        return before !== scene
    }
    @Synchronized fun lasso(polygon: List<Vec2>) {
        selected = index.queryPolygon(polygon).filterTo(mutableSetOf()) { id ->
            val item = byId.getValue(id)
            item.intersects(polygon)
        }
    }
    @Synchronized fun selectionBounds(includeMasked: Boolean = false) = selected.takeIf { it.isNotEmpty() }?.let { ids ->
        Bounds.of(ids.flatMap { id ->
            val item = byId.getValue(id)
            // The index and selection box follow the visible crop. Rotation must
            // also keep the hidden corners writable if the user later uncrops it.
            if (includeMasked && item is ImageElement && (item.cropRect != null || item.cropPolygon != null))
                item.handles() else item.bounds.corners
        })
    }
    @Synchronized fun selectionFrame(): SelectionFrame? =
        oriented ?: selectedBox()?.selectionFrame() ?: selectionBounds()?.let { SelectionFrame(it) }

    @Synchronized fun selectedElements(): List<SceneElement> =
        selected.map { byId.getValue(it) }.sortedWith(sceneOrder)

    @Synchronized fun rotateSelectionTo(degrees: Float) {
        val start = selectionFrame() ?: return
        val target = start.turnTo(degrees,selectionBounds(includeMasked=true) ?: return) ?: return
        if (target == start) return
        val previous = scene
        transform(radians=start.turnRadians(target.degrees))
        if (scene !== previous) oriented = target
    }
    @Synchronized fun clearSelection() { selected = emptySet() }
    @Synchronized fun deleteSelection() = replace(selected) { emptyList() }

    private fun SceneElement.atLayer(layer: Int): SceneElement = when (this) {
        is StrokeElement -> copy(zIndex=layer,underlay=false)
        is ShapeElement -> copy(zIndex=layer)
        is TextElement -> copy(zIndex=layer)
        is ImageElement -> copy(zIndex=layer)
        is ExcerptCardElement -> copy(zIndex=layer)
        is TapeElement -> copy(zIndex=layer)
    }
    @Synchronized fun selectOnly(id: String) { selected = if (id in byId) setOf(id) else emptySet() }
    @Synchronized fun selectedBox() = selected.singleOrNull()?.let { byId[it] as? BoxElement }
    @Synchronized fun element(id: String) = byId[id]
    @Synchronized fun updateElement(next: SceneElement) {
        if (byId[next.id]?.javaClass == next.javaClass) replace(setOf(next.id)) { listOf(next) }
    }
    @Synchronized fun toggleAllTapes() {
        val tapes = scene.tapes
        if (tapes.isEmpty()) return
        val reveal = tapes.any { !it.revealed }
        replace(tapes.mapTo(mutableSetOf()) { it.id }) { listOf((it as TapeElement).copy(revealed=reveal)) }
    }
    @Synchronized fun copySelection(): PaneSelection? {
        val center = selectionBounds()?.center ?: return null
        return PaneSelection(documentId,scene.elements.filter { it.id in selected }.sortedWith(sceneOrder),center)
    }
    @Synchronized fun paste(clip: PaneSelection, target: Vec2): Boolean {
        if (documentId != clip.owner) return false
        val delta = target-clip.center
        if (clip.elements.any { !it.bounds.canMove(clip.center,delta,1f,0f) }) return false
        insertCopies(clip.elements.map { it.moved(clip.center,delta,1f,0f,null,true) ?: return false })
        return true
    }

    @Synchronized fun reorder(step: LayerStep) {
        if (selected.isEmpty()) return
        val ordered = scene.elements.sortedWith(sceneOrder)
        val changed = ordered.toMutableList()
        fun raise(i: Int,j: Int) {
            if (changed[i].id in selected && changed[j].id !in selected)
                java.util.Collections.swap(changed,i,j)
        }
        when (step) {
            LayerStep.UP -> for (i in changed.lastIndex-1 downTo 0) raise(i,i+1)
            LayerStep.DOWN -> for (i in 1..changed.lastIndex) raise(i,i-1)
            LayerStep.FRONT -> changed.sortBy { it.id in selected }
            LayerStep.BACK -> changed.sortBy { it.id !in selected }
        }
        if (changed == ordered) return
        val layers = changed.mapIndexed { i,e -> e.id to i }.toMap()
        replace(byId.keys) { listOf(it.atLayer(layers.getValue(it.id))) }
    }

    private fun insertCopies(sources: List<SceneElement>) {
        val maxZ = scene.elements.maxOfOrNull { it.zIndex } ?: -1
        val compact = maxZ >= Int.MAX_VALUE - sources.size
        val originals = if (compact) scene.elements.withIndex().toList() else emptyList()
        val rebased = originals.sortedWith { a,b -> sceneOrder.compare(a.value,b.value) }.mapIndexed { layer,item ->
            IndexedValue(item.index,item.value.atLayer(layer))
        }.sortedBy { it.index }
        val top = if (compact) scene.elements.lastIndex else maxZ
        val copies = sources.mapIndexed { i,e -> IndexedValue(scene.elements.size+i,e.atLayer(top+1+i)) }
        record(Edit(originals,rebased+copies))
        selected = copies.mapTo(mutableSetOf()) { it.value.id }
    }
    @Synchronized fun transform(
        delta: Vec2 = Vec2(0f,0f), scale: Float = 1f, radians: Float = 0f,
        color: Int? = null, duplicate: Boolean = false
    ) {
        val bounds = selectionBounds(includeMasked=radians != 0f) ?: return
        val pose = selectionFrame() ?: return
        val center = pose.center
        require(scale in .05f..20f && radians.isFinite())
        if (!bounds.canMove(center,delta,scale,radians)) return
        val next = pose.moved(delta,scale,radians)
        if (radians != 0f && next.corners.any { !it.writable() }) return
        // A very small local frame can round to zero at the world limit. Reject the
        // entire command before mutating either the index or a mixed selection.
        val changed = selected.associateWith {
            byId.getValue(it).moved(center,delta,scale,radians,color,duplicate) ?: return
        }
        if (duplicate) insertCopies(scene.elements.filter { it.id in selected }.sortedWith(sceneOrder).map { changed.getValue(it.id) })
        else {
            replace(selected) { listOf(changed.getValue(it.id)) }
            oriented = next
        }
    }
    @Synchronized fun undo() { if (history.undo()) { selected = emptySet(); dirty(scene) } }
    @Synchronized fun redo() { if (history.redo()) { selected = emptySet(); dirty(scene) } }
}
