package com.inkslate.notes

import com.inkslate.canvas.*
import java.util.UUID

internal data class InkStyle(val pen: Preset,val alpha: Float)

/**
 * Share immutable batches, never a mutable list or a previous prediction. Normally one packet
 * is consumed at a time. A renderer coalescing requests can recover any missing prefix without
 * copying the full stroke on every MotionEvent.
 */
internal class SampleBatch(val points: List<StrokePoint>,private val previous: SampleBatch?) {
    val sequence: Int = (previous?.sequence ?: 0)+1

    fun after(consumed: Int): List<StrokePoint> {
        if (sequence == consumed+1) return points
        val missing = ArrayDeque<SampleBatch>()
        var batch: SampleBatch? = this
        while (batch != null && batch.sequence > consumed) {
            missing.addFirst(batch)
            batch = batch.previous
        }
        return missing.flatMap { it.points }
    }
}

internal sealed interface Preview {
    data class Trace(val style: InkStyle,val batch: SampleBatch,val prediction: StrokePoint?,
                     val eraserTip: Vec2? = null) : Preview
    data class Drag(val bounds: Bounds,val sequence: Int,val pose: SelectionFrame? = null) : Preview
    data class Rotate(val elements: List<SceneElement>,val ids: Set<String>,
                      val original: SelectionFrame,val pose: SelectionFrame) : Preview
    data class Object(val element: BoxElement,val sequence: Int,val editing: Boolean,
                      val crop: CropMode? = null,val outline: List<Vec2> = emptyList()) : Preview
}

/** Input-thread transaction. The active page, preset and selection are fixed at DOWN. */
internal class InkGesture(
    val pane: DocumentPaneSession, val tool: Tool, start: Vec2, density: Float, scale: Float,
    val cropMode: CropMode? = null, heldPreset: Preset? = null
) {
    private val tools = pane.tools
    private val brush = heldPreset ?: tools.preset
    private val selectedIds = pane.selected
    private val originalScene = pane.scene
    private val unit = density/scale
    private val pose = if (tool == Tool.LASSO && cropMode == null) pane.selectionFrame() else null
    private val rotation = pose?.takeIf { it.hitTurn(start,unit) }?.let { RotationDrag(it,start,pane) }
    private val drag = if (tool == Tool.LASSO && rotation == null) pane.selectedBox()?.let {
        ObjectDrag.at(it,start,14*unit,cropMode)
    } else null
    private val selection = if (rotation == null && drag == null && pose?.contains(start) == true)
        pane.selectionBounds() else null
    val dragSelection get() = selection != null || drag != null || rotation != null
    val editedId get() = drag?.start?.id
    private val radius = tools.eraserRadius
    private val style = when (tool) {
        Tool.INK -> if (brush.brush == BrushType.HIGHLIGHTER)
            InkStyle(brush.copy(color=brush.color or 0xff000000.toInt()),
                brush.markerOpacity.takeIf { it.isFinite() }?.coerceIn(.15f,.65f) ?: .38f)
        else InkStyle(brush,1f)
        Tool.ERASER -> InkStyle(Preset(BrushType.BALLPOINT,0xff7998ae.toInt(),2*radius),.32f)
        Tool.LASSO -> InkStyle(Preset(BrushType.BALLPOINT,0xff3689ef.toInt(),1.5f*density/scale),1f)
    }
    private val real = mutableListOf<StrokePoint>()
    private var sent = 0
    private var latest: SampleBatch? = null
    private var closed = false
    val last get() = real.lastOrNull()
    val laser get() = tool == Tool.INK && style.pen.brush == BrushType.LASER
    private var held: ShapeElement? = null
    private var heldAt: Vec2? = null
    private var version = 0
    val canHold get() = tool == Tool.INK && !closed && !laser &&
        style.pen.brush != BrushType.HIGHLIGHTER && held == null

    fun hold(): Boolean {
        if (!canHold || !validFor(pane)) return false
        val figure = ShapeRecognizer.recognize(real.map { it.pos },unit) ?: return false
        held = figure.element(UUID.randomUUID().toString(),style.pen,style.alpha,pane.nextLayer())
        heldAt = real.last().pos
        return true
    }

    private fun adjusted(): ShapeElement? {
        val original = held ?: return null
        val anchor = checkNotNull(heldAt)
        val move = real.last().pos-anchor
        if (move.length() < 2*unit) return original
        val shape = original.figure
        if (shape.kind == ShapeKind.LINE || shape.kind == ShapeKind.ARROW)
            return original.withHandle(1,shape.nodes[1]+move)
        val c = shape.bounds.center
        val radius = (anchor-c).length().coerceAtLeast(unit)
        val ratio = ((real.last().pos-c).length()/radius).coerceIn(.1f,10f)
        val next = shape.mapped { c+(it-c)*ratio }
        return original.copy(frame=next.bounds,geometry=next)
    }

    fun shortTap(): Boolean = real.isNotEmpty() && held == null && !laser && rotation == null &&
        real.last().timestampMs-real.first().timestampMs <= 300L &&
        real.all { (it.pos-real.first().pos).length() <= 6*unit }

    fun validFor(current: DocumentPaneSession?): Boolean =
        !closed && current === pane && pane.tools.tool == tools.tool && pane.tools.stylusOnly == tools.stylusOnly &&
            (tool != Tool.INK || pane.tools.preset == tools.preset) &&
            (tool != Tool.ERASER || pane.tools.eraser == tools.eraser &&
                pane.tools.eraserRadius == radius && pane.tools.highlighterOnly == tools.highlighterOnly) &&
            (!dragSelection || pane.selected === selectedIds && pane.scene === originalScene)

    fun append(p: StrokePoint) {
        check(!closed)
        if (last != p) {
            real.add(p)
            drag?.append(p.pos)
            rotation?.append(p.pos)
        }
    }

    private fun delta() = real.last().pos - real.first().pos

    fun preview(prediction: StrokePoint?): Preview {
        check(!closed && real.isNotEmpty())
        version++
        rotation?.let { return it.preview() }
        drag?.let {
            val item = if (it.crop == CropMode.FREEHAND) it.start else it.result(real.last().pos)
            return Preview.Object(item,version,true,it.crop,it.outline())
        }
        adjusted()?.let { return Preview.Object(it,version,false) }
        selection?.let { box ->
            val offset = delta()
            return Preview.Drag(box.move(offset),real.size,pose?.moved(offset,1f,0f))
        }
        val batch = SampleBatch(real.subList(sent,real.size).toList(),latest)
        latest = batch
        sent = real.size
        return Preview.Trace(style,batch,prediction,if (tool == Tool.ERASER) real.last().pos else null)
    }

    fun cancel() { closed = true }

    /** A lifecycle stop finalizes only real ink. An incomplete erase or lasso is not an edit. */
    fun finish(inkOnly: Boolean = false): Boolean {
        if (!validFor(pane) || real.isEmpty()) return false
        closed = true
        if (laser || inkOnly && tool != Tool.INK) return false
        rotation?.let {
            pane.rotateSelectionTo(it.pose.degrees)
            return true
        }
        drag?.let {
            pane.updateElement(it.result(real.last().pos))
            return true
        }
        adjusted()?.let {
            pane.add(it)
            return true
        }
        when (tool) {
            Tool.INK -> {
                val pen = style.pen
                pane.add(StrokeElement(UUID.randomUUID().toString(),pen.brush,pen.color,pen.width,
                    style.alpha,real.toList(),pane.nextLayer()))
            }
            Tool.ERASER -> pane.erase(real.map { it.pos },radius,tools.eraser,tools.highlighterOnly)
            Tool.LASSO -> if (dragSelection) pane.transform(delta=delta())
                else if (cropMode == null) pane.lasso(real.map { it.pos })
        }
        return true
    }
}
