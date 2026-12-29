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
    data class Trace(val style: InkStyle,val batch: SampleBatch,val prediction: StrokePoint?) : Preview
    data class Drag(val bounds: Bounds,val sequence: Int) : Preview
}

/** Input-thread transaction. The active page, preset and selection are fixed at DOWN. */
internal class InkGesture(
    val pane: DocumentPaneSession, val tool: Tool, start: Vec2, density: Float, scale: Float
) {
    private val tools = pane.tools
    private val selectedIds = pane.selected
    private val originalScene = pane.scene
    private val selection = if (tool == Tool.LASSO) pane.selectionBounds()?.takeIf { start in it } else null
    val dragSelection get() = selection != null
    private val radius = 13f*density/scale
    private val style = when (tool) {
        Tool.INK -> InkStyle(tools.preset,if (tools.preset.brush == BrushType.HIGHLIGHTER) .38f else 1f)
        Tool.ERASER -> InkStyle(Preset(BrushType.BALLPOINT,0xff7998ae.toInt(),2*radius),.32f)
        Tool.LASSO -> InkStyle(Preset(BrushType.BALLPOINT,0xff3689ef.toInt(),1.5f*density/scale),1f)
    }
    private val real = mutableListOf<StrokePoint>()
    private var sent = 0
    private var latest: SampleBatch? = null
    private var closed = false
    val last get() = real.lastOrNull()

    fun validFor(current: DocumentPaneSession?): Boolean =
        !closed && current === pane && pane.tools.tool == tools.tool && pane.tools.stylusOnly == tools.stylusOnly &&
            (!dragSelection || pane.selected === selectedIds && pane.scene === originalScene)

    fun append(p: StrokePoint) {
        check(!closed)
        if (last != p) real.add(p)
    }

    private fun delta() = real.last().pos - real.first().pos

    fun preview(prediction: StrokePoint?): Preview {
        check(!closed && real.isNotEmpty())
        selection?.let { box ->
            val offset = delta()
            return Preview.Drag(Bounds(box.l+offset.x,box.t+offset.y,box.r+offset.x,box.b+offset.y),real.size)
        }
        val batch = SampleBatch(real.subList(sent,real.size).toList(),latest)
        latest = batch
        sent = real.size
        return Preview.Trace(style,batch,prediction)
    }

    fun cancel() { closed = true }

    /** A lifecycle stop finalizes only real ink. An incomplete erase or lasso is not an edit. */
    fun finish(inkOnly: Boolean = false): Boolean {
        if (!validFor(pane) || real.isEmpty()) return false
        closed = true
        if (inkOnly && tool != Tool.INK) return false
        when (tool) {
            Tool.INK -> {
                val pen = style.pen
                val layer = pane.scene.elements.maxOfOrNull { it.zIndex } ?: -1
                pane.add(StrokeElement(UUID.randomUUID().toString(),pen.brush,pen.color,pen.width,
                    style.alpha,real.toList(),layer.coerceAtMost(Int.MAX_VALUE-1)+1))
            }
            Tool.ERASER -> pane.erase(real.map { it.pos },radius,tools.eraser)
            Tool.LASSO -> if (dragSelection) pane.transform(delta=delta()) else pane.lasso(real.map { it.pos })
        }
        return true
    }
}
