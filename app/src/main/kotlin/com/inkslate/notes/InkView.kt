package com.inkslate.notes

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.*
import android.view.MotionEvent.*
import android.widget.FrameLayout
import androidx.graphics.lowlatency.CanvasFrontBufferedRenderer
import androidx.input.motionprediction.MotionEventPredictor
import com.inkslate.canvas.*
import java.util.UUID
import kotlin.math.*

/** UI thread owns the gesture. The graphics callback receives immutable segment copies. */
class InkView(context: Context) : FrameLayout(context) {
    private lateinit var model: NotebookModel
    internal fun bind(notebook: NotebookModel) { model = notebook }
    private val surface = SurfaceView(context)
    private val painter = InkRenderer()
    private var renderer: CanvasFrontBufferedRenderer<Segment>? = null
    private var predictor: MotionEventPredictor? = null
    private val density = resources.displayMetrics.density
    private val gap = 12f*density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var tr = ViewportTransform()
    private var anchor = 0
    private var reset = -1
    private var lastRevision = -1
    private var lastDark = false
    private var framePending = false
    private val submitFrame = Runnable {
        framePending = false
        if (drawSheet == null) renderer?.renderMultiBufferedLayer(emptyList())
    }
    private var hover: Vec2? = null
    private var ring = false
    private val cursor = object : View(context) {
        private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xff3689ef.toInt()
            strokeWidth = 1.6f*density
            style = Paint.Style.STROKE
        }
        override fun onDraw(canvas: Canvas) {
            hover?.let { canvas.drawCircle(it.x,it.y,(if (ring) 13f else 3f)*density,pen) }
        }
    }
    private var drawSheet: Sheet? = null
    private val real = mutableListOf<StrokePoint>()
    private var tool = Tool.INK
    private var box = PenBox()
    private var dragSelection = false
    private var penId = -1
    private var blocked = false
    private val taps = TapSequence(slop)
    private var gestureId = 0L
    private var lastCenter: Vec2? = null
    private var distance = 0f
    private var panX = 0f
    private var pinched = false

    init {
        addView(surface,LayoutParams(-1,-1))
        addView(cursor,LayoutParams(-1,-1))
        isClickable = true
    }
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // AndroidX registers SurfaceHolder.Callback2 and rebuilds hardware buffers on surfaceChanged.
        renderer = CanvasFrontBufferedRenderer(surface,painter)
        if (::model.isInitialized && width > 0) redraw()
    }
    override fun onDetachedFromWindow() {
        abort()
        removeCallbacks(submitFrame)
        framePending = false
        renderer?.release(true)
        renderer = null
        super.onDetachedFromWindow()
    }
    override fun onSizeChanged(w: Int,h: Int,oldw: Int,oldh: Int) {
        super.onSizeChanged(w,h,oldw,oldh)
        if (!::model.isInitialized || w == 0 || h == 0 || model.pages.isEmpty()) return
        abort()
        if (oldw > 0 && oldh > 0 && reset == model.reset && anchor in model.pages.indices) {
            tr = layoutForBook().reflow(anchor,Vec2(oldw.toFloat(),oldh.toFloat()),tr)
        } else fit()
        redraw()
    }
    fun update(revision: Int,dark: Boolean) {
        if (width == 0 || model.pages.isEmpty()) return
        if (reset != model.reset) { abort(); fit() }
        else if (revision == lastRevision && lastDark == dark) return
        lastRevision = revision
        lastDark = dark
        if (drawSheet == null) redraw()
    }

    private fun layoutForBook(): PageLayout {
        val page = model.pages[anchor]
        return PageLayout(Vec2(width.toFloat(),height.toFloat()),Vec2(page.width,page.height),
            gap,model.continuous,model.pages.lastIndex)
    }
    private fun fit() {
        val recreate = reset == -1
        reset = model.reset
        anchor = model.index
        val layout = layoutForBook()
        val pane = model.active
        val oldSize = pane?.viewportSize
        tr = if (recreate && oldSize != null) layout.reflow(anchor,oldSize,pane.viewport)
            else layout.fit(anchor)
    }

    private fun redraw(commit: Boolean = false) {
        if (width <= 0 || anchor !in model.pages.indices) return
        val layout = layoutForBook()
        val sheets = mutableListOf<Sheet>()
        val radius = if (model.continuous) 2 else 0
        for (i in anchor-radius..anchor+radius) {
            val page = model.pages.getOrNull(i) ?: continue
            val local = tr.pan(Vec2(0f,(i-anchor)*layout.stride(tr)))
            val pane = model.sessionAt(i)
            pane?.viewport = local
            pane?.viewportSize = layout.window
            if (local.offset.y > height || local.offset.y+page.height*local.scale < 0) continue
            sheets.add(Sheet(pane,local,page.width,page.height,PageTemplate.valueOf(page.template),
                pane?.selectionBounds(),model.isDamaged(i)))
        }
        painter.frame = Frame(sheets,model.dark)
        if (commit) {
            removeCallbacks(submitFrame)
            framePending = false
            renderer?.commit()
        } else if (!framePending && isAttachedToWindow) {
            // Coalesce rapid pan, zoom and async page updates at the display frame rate.
            // Actual pen segments bypass this queue.
            framePending = true
            postOnAnimation(submitFrame)
        }
    }
    private fun abort() {
        if (drawSheet != null) renderer?.cancel()
        drawSheet = null
        real.clear()
        predictor = null
    }
    private fun isPen(e: MotionEvent,i: Int) = e.getToolType(i) == TOOL_TYPE_STYLUS || e.getToolType(i) == TOOL_TYPE_ERASER
    private fun erasing(e: MotionEvent,i: Int) = e.getToolType(i) == TOOL_TYPE_ERASER ||
        e.buttonState and BUTTON_STYLUS_PRIMARY != 0 || model.active?.tools?.tool == Tool.ERASER

    override fun onHoverEvent(event: MotionEvent): Boolean {
        if (!isPen(event,0)) return super.onHoverEvent(event)
        hover = if (event.actionMasked == ACTION_HOVER_EXIT) null else Vec2(event.x,event.y)
        ring = erasing(event,0)
        cursor.invalidate()
        return true
    }

    private fun point(e: MotionEvent,i: Int,h: Int,transform: ViewportTransform,prev: StrokePoint?): StrokePoint {
        fun axis(code: Int) = if (h < 0) e.getAxisValue(code,i) else e.getHistoricalAxisValue(code,i,h)
        val x = if (h < 0) e.getX(i) else e.getHistoricalX(i,h)
        val y = if (h < 0) e.getY(i) else e.getHistoricalY(i,h)
        val v = transform.world(Vec2(x,y))
        val tilt = axis(AXIS_TILT).takeIf { it.isFinite() }?.coerceIn(0f,1.57f) ?: 0f
        val angle = axis(AXIS_ORIENTATION).takeIf { it.isFinite() } ?: 0f
        val pressure = if (h < 0) e.getAxisValue(AXIS_PRESSURE,i) else e.getHistoricalPressure(i,h)
        val p = if (isPen(e,i) && pressure > 0f) pressure.coerceAtMost(1.5f)
            else (prev?.pressure ?: .48f)*.75f + .12f
        return StrokePoint(v.x,v.y,p,sin(angle)*tilt,-cos(angle)*tilt,
            if (h < 0) e.eventTime else e.getHistoricalEventTime(h))
    }
    private fun start(e: MotionEvent,i: Int) {
        if (model.busy) return
        val screen = Vec2(e.getX(i),e.getY(i))
        val sheet = painter.frame.sheets.firstOrNull {
            it.pane != null && it.transform.world(screen) in Bounds(0f,0f,it.width,it.height)
        } ?: return
        val pane = sheet.pane ?: return
        val target = model.pages.indexOfFirst { it.id == pane.pageId }
        if (target < 0) return
        if (target != anchor) {
            anchor = target
            tr = sheet.transform
            model.focus(target)
        }
        box = pane.tools
        tool = if (erasing(e,i)) Tool.ERASER else box.tool
        dragSelection = tool == Tool.LASSO && sheet.selected?.contains(sheet.transform.world(screen)) == true
        if (framePending) {
            removeCallbacks(submitFrame)
            submitFrame.run()
        }
        drawSheet = sheet
        gestureId++
        if (tool == Tool.INK && e.pointerCount == 1 && e.actionMasked == ACTION_DOWN)
            predictor = MotionEventPredictor.newInstance(surface)
        sample(e,i,false)
    }
    private fun sample(e: MotionEvent,i: Int,end: Boolean) {
        val sheet = drawSheet ?: return
        val scale = sheet.transform.scale
        val from = (real.size-1).coerceAtLeast(0)
        for (h in 0..e.historySize) {
            val p = point(e,i,if (h == e.historySize) -1 else h,sheet.transform,real.lastOrNull())
            // Pressure, tilt and time may change even when a stationary nib does not move.
            if (real.lastOrNull() != p) real.add(p)
        }
        val preset = box.preset
        val preview = when (tool) {
            Tool.INK -> preset
            Tool.ERASER -> Preset(BrushType.BALLPOINT,0xff7998ae.toInt(),26*density/scale)
            Tool.LASSO -> Preset(BrushType.BALLPOINT,0xff3689ef.toInt(),1.5f*density/scale)
        }
        val alpha = when {
            tool == Tool.ERASER -> .32f
            preview.brush == BrushType.HIGHLIGHTER -> .38f
            else -> 1f
        }
        val segment = StrokeElement("",preview.brush,preview.color,preview.width.coerceIn(.01f,1024f),
            alpha,real.subList(from,real.size).toList(),0)
        val forecast = predictor?.let { pred ->
            if (e.pointerCount != 1) { predictor = null; return@let null }
            try {
                pred.record(e)
                if (end) null else pred.predict()?.let { predicted ->
                    try {
                        val p = point(predicted,0,-1,sheet.transform,real.last())
                        if (p.timestampMs > real.last().timestampMs && (p.pos-real.last().pos).length()*scale < 80*density)
                            segment.copy(points=listOf(real.last(),p)) else null
                    } finally { predicted.recycle() }
                }
            } catch (_: IllegalArgumentException) { predictor = null; null }
              catch (_: IllegalStateException) { predictor = null; null }
        }
        if (!end) {
            renderer?.renderFrontBufferedLayer(Segment(gestureId,sheet,segment,forecast,model.dark))
            return
        }
        val pane = sheet.pane!!
        if (!model.busy && model.active === pane) when (tool) {
            Tool.INK -> pane.add(segment.copy(id=UUID.randomUUID().toString(),points=real.toList(),
                zIndex=(pane.scene.elements.maxOfOrNull { it.zIndex } ?: -1)+1))
            Tool.ERASER -> pane.erase(real.map { it.pos },13*density/scale,box.eraser)
            Tool.LASSO -> if (dragSelection) pane.transform(delta=real.last().pos-real.first().pos)
                else pane.lasso(real.map { it.pos })
        }
        real.clear()
        drawSheet = null
        predictor = null
        model.refresh()
        lastRevision = model.revision
        redraw(true)
    }

    private fun navigate(e: MotionEvent,indices: List<Int>,apply: Boolean) {
        if (indices.isEmpty()) { lastCenter = null; return }
        val positions = indices.map { Vec2(e.getX(it),e.getY(it)) }
        val center = positions.reduce(Vec2::plus)*(1f/positions.size)
        val span = if (positions.size >= 2) (positions[1]-positions[0]).length() else 0f
        val previous = lastCenter
        if (apply && previous != null && taps.moved) {
            val delta = center-previous
            val factor = if (distance > slop && span > slop) span/distance else 1f
            if (abs(factor-1f) > .015f) pinched = true
            val (page,view) = layoutForBook().navigate(anchor,tr,previous,delta,factor)
            tr = view
            panX += delta.x
            if (page != anchor) {
                anchor = page
                model.focus(page)
            }
            redraw()
        }
        lastCenter = center
        distance = span
    }

    override fun performClick(): Boolean { super.performClick(); return true }
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val action = e.actionMasked
        val i = e.actionIndex
        if (action == ACTION_DOWN) {
            abort()
            parent?.requestDisallowInterceptTouchEvent(true)
            penId = -1
            blocked = false
            taps.reset(e.eventTime)
            pinched = false
            panX = 0f
            lastCenter = null
            hover = null
            cursor.invalidate()
        }
        if (!::model.isInitialized || action == ACTION_CANCEL || model.busy || reset != model.reset || model.pages.isEmpty()) {
            abort()
            blocked = true
            return true
        }
        val down = action == ACTION_DOWN || action == ACTION_POINTER_DOWN
        val up = action == ACTION_UP || action == ACTION_POINTER_UP
        val cancelled = e.flags and FLAG_CANCELED != 0
        val indices = (0 until e.pointerCount).toList()
        if (down && !cancelled && isPen(e,i)) {
            abort()
            penId = e.getPointerId(i)
            blocked = true
            start(e,i)
            return true
        }
        if (penId >= 0) {
            val idx = e.findPointerIndex(penId)
            if (idx < 0 || (cancelled && idx == i)) { abort(); penId = -1 }
            else if (up && idx == i) { sample(e,idx,true); penId = -1 }
            else if (action == ACTION_MOVE) sample(e,idx,false)
            return true
        }
        if (blocked) return true
        if (cancelled || indices.any { e.getTouchMajor(it) > 42*density || e.getSize(it) > .65f }) {
            abort()
            blocked = true
            return true
        }
        if (down) {
            taps.down(e.getPointerId(i),Vec2(e.getX(i),e.getY(i)),e.pointerCount)
            if (taps.maximum > 1) abort()
            else if (model.active?.tools?.stylusOnly == false) start(e,i)
        }
        if (!taps.moved) for (j in indices) {
            val id = e.getPointerId(j)
            for (h in 0 until e.historySize) taps.track(id,Vec2(e.getHistoricalX(j,h),e.getHistoricalY(j,h)))
            taps.track(id,Vec2(e.getX(j),e.getY(j)))
        }
        if (drawSheet != null) {
            if (!down) sample(e,0,up)
        } else if (taps.maximum > 1 || model.active?.tools?.stylusOnly != false) {
            navigate(e,indices.filterNot { up && it == i },action == ACTION_MOVE)
            if (action == ACTION_UP) {
                when (taps.tapCount(e.eventTime)) {
                    1 -> performClick()
                    2 -> model.edit { undo() }
                    3 -> model.edit { redo() }
                    0 -> if (!model.continuous && !pinched && abs(panX) > max(72*density,width*.18f) &&
                        tr.scale <= layoutForBook().fitScale*1.05f) model.jump(anchor + if (panX < 0) 1 else -1)
                }
            }
        }
        return true
    }
}
