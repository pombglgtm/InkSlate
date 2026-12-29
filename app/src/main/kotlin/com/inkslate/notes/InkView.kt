package com.inkslate.notes

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.view.*
import android.view.MotionEvent.*
import android.widget.FrameLayout
import androidx.graphics.lowlatency.CanvasFrontBufferedRenderer
import androidx.input.motionprediction.MotionEventPredictor
import com.inkslate.canvas.*
import com.inkslate.pdf.*
import kotlinx.coroutines.*
import kotlin.math.*

/** UI thread owns the gesture. The graphics callback receives immutable segment copies. */
class InkView(context: Context) : FrameLayout(context) {
    private lateinit var model: NotebookModel
    private lateinit var lifecycle: EditorLifecycle
    private val finishInput = { finishForStop() }

    internal fun bind(notebook: NotebookModel,owner: EditorLifecycle) {
        model = notebook
        lifecycle = owner
    }

    private var pageSource: Any? = null
    private var strip: PageStrip? = null
    private var tileJob: Job? = null
    private var requested: Pair<PdfTiles, List<PdfTileKey>>? = null

    private fun cancelTiles() {
        requested = null
        tileJob?.cancel()
        tileJob = null
    }

    private fun requestTiles(pdf: PdfTiles?, sheets: List<Sheet>) {
        if (!surfaceReady || pdf == null) return cancelTiles()
        val request = pdf to sheets.flatMap { it.keys }
        if (request == requested) return
        cancelTiles()
        requested = request
        if (request.second.isEmpty()) return
        tileJob = CoroutineScope(Dispatchers.Main.immediate).launch {
            fun isCurrent() = requested === request && surfaceReady && model.pdf?.tiles === pdf
            try {
                pdf.load(request.second) {
                    post {
                        if (isCurrent()) {
                            frames.invalidate()
                            if (gesture == null && !framePending) {
                                framePending = true
                                postOnAnimation(submitFrame)
                            }
                        }
                    }
                }
            } catch (e: CancellationException) { throw e }
              catch (_: Exception) { if (isCurrent()) model.message = "PDF 页面渲染失败，请重新打开" }
              catch (_: OutOfMemoryError) { if (isCurrent()) model.message = "内存不足，请降低缩放倍率" }
        }
    }

    private val surface = SurfaceView(context)
    private var painter = InkRenderer()
    private var renderer: CanvasFrontBufferedRenderer<Segment>? = null
    private var predictor: MotionEventPredictor? = null
    private val density = resources.displayMetrics.density
    private val guard = PalmGuard(density)
    private val gap = 12f*density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var tr = ViewportTransform()
    private var anchor = 0
    private var reset = -1
    private val frames = FrameInvalidation()
    private var framePending = false
    private var surfaceReady = false
    private val submitFrame = Runnable {
        framePending = false
        if (gesture == null) submitScene() else frames.invalidate()
    }
    private val surfaceEvents = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) { frames.invalidate() }
        override fun surfaceChanged(holder: SurfaceHolder,format: Int,width: Int,height: Int) {
            surfaceReady = width > 0 && height > 0
            // AndroidX already owns the buffer recreation. Publish a new scene for that surface.
            finishForStop()
            redraw()
        }
        override fun surfaceDestroyed(holder: SurfaceHolder) {
            surfaceReady = false
            cancelTiles()
            finishForStop()
            renderer?.cancel()
            frames.invalidate()
        }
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
    private var gesture: InkGesture? = null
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
        lifecycle.attach(finishInput)
        // A released renderer can finish on its old thread. Do not reuse its Paint or path cache.
        painter = InkRenderer()
        renderer = CanvasFrontBufferedRenderer(surface,painter)
        surfaceReady = surface.holder.surface.isValid
        surface.holder.addCallback(surfaceEvents)
        if (width > 0 && model.pages.isNotEmpty()) {
            if (reset != model.reset) fit()
            redraw()
        }
    }

    override fun onDetachedFromWindow() {
        finishForStop()
        lifecycle.detach(finishInput)
        cancelTiles()
        surfaceReady = false
        surface.holder.removeCallback(surfaceEvents)
        removeCallbacks(submitFrame)
        framePending = false
        renderer?.release(true)
        renderer = null
        frames.invalidate()
        super.onDetachedFromWindow()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!::model.isInitialized) return
        if (!hasWindowFocus) finishForStop() else if (frames.pendingRedraw) redraw()
    }

    override fun onSizeChanged(w: Int,h: Int,oldw: Int,oldh: Int) {
        super.onSizeChanged(w,h,oldw,oldh)
        if (!::model.isInitialized || w == 0 || h == 0 || model.pages.isEmpty()) return
        finishForStop()
        if (oldw > 0 && oldh > 0 && reset == model.reset && anchor in model.pages.indices) {
            tr = layoutForBook().reflow(anchor,Vec2(oldw.toFloat(),oldh.toFloat()),tr)
        } else fit()
        redraw()
    }

    fun update(revision: Int,dark: Boolean) {
        if (width == 0 || height == 0 || model.pages.isEmpty()) return
        if (reset != model.reset) {
            guard.cancel(SystemClock.uptimeMillis())
            abort(restore=false)
            fit()
            redraw()
            return
        }
        if (frames.request(revision,dark,gesture != null)) redraw()
        else if (gesture?.validFor(model.active) == false) {
            guard.cancel(SystemClock.uptimeMillis())
            abort()
        }
    }

    private fun layoutForBook(): PageLayout {
        if (pageSource !== model.pages) {
            pageSource = model.pages
            strip = PageStrip(model.pages.map { Vec2(it.width, it.height) })
        }
        val page = model.pages[anchor]
        return PageLayout(Vec2(width.toFloat(),height.toFloat()),Vec2(page.width,page.height),
            gap,model.continuous,model.pages.lastIndex,strip)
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

    private fun redraw(commit: Boolean = false,hideSelection: Boolean = false) {
        if (width <= 0 || anchor !in model.pages.indices) return
        val layout = layoutForBook()
        val sheets = mutableListOf<Sheet>()
        val radius = if (model.continuous) 2 else 0
        val visiblePages = (anchor-radius..anchor+radius).filter { i ->
            val page = model.pages.getOrNull(i) ?: return@filter false
            val local = layout.relative(anchor,i,tr)
            local.offset.y < height && local.offset.y + page.height * local.scale > 0
        }
        val tiles = model.pdf?.tiles
        val count = visiblePages.count { model.pages[it].sourcePdfPageIndex != null }
        for (i in visiblePages) {
            val page = model.pages.getOrNull(i) ?: continue
            val local = layout.relative(anchor,i,tr)
            val pane = model.sessionAt(i)
            pane?.viewport = local
            pane?.viewportSize = layout.window
            val pdf = tiles?.takeIf { page.sourcePdfPageIndex != null }
            val visible = Bounds.of(listOf(local.world(Vec2(0f,0f)),local.world(Vec2(width.toFloat(),height.toFloat()))))
            val keys = pdf?.keys(requireNotNull(page.sourcePdfPageIndex),page.width,page.height,visible,
                local.scale,count).orEmpty()
            sheets.add(Sheet(pane,local,page.width,page.height,PageTemplate.valueOf(page.template),
                if (hideSelection && i == anchor) null else pane?.selectionBounds(),model.isDamaged(i),pdf,keys))
        }
        painter.frame = Frame(sheets,model.dark,model.revision)
        requestTiles(tiles,sheets)
        frames.invalidate()
        if (commit) {
            removeCallbacks(submitFrame)
            framePending = false
            submitScene(commit=true)
        } else if (!framePending && isAttachedToWindow) {
            framePending = true
            postOnAnimation(submitFrame)
        }
    }

    private fun submitScene(commit: Boolean = false) {
        val target = renderer ?: return
        if (!surfaceReady || !surface.holder.surface.isValid) return
        val snapshot = painter.frame
        // Do not add a pen commit for every pan frame. A direct scene request has no active ink.
        if (commit) target.commit() else target.renderMultiBufferedLayer(emptyList())
        frames.submitted(snapshot.revision,snapshot.dark)
    }

    private fun clearInput() {
        painter.front.end()
        gesture = null
        drawSheet = null
        predictor = null
    }

    private fun abort(restore: Boolean = true) {
        gesture?.let {
            it.cancel()
            clearInput()
            renderer?.cancel()
        }
        // Async page loads or dark-mode changes may have arrived during a stroke.
        if (restore && ::model.isInitialized && reset == model.reset &&
            frames.request(model.revision,model.dark,false)) redraw()
    }

    private fun finish(inkOnly: Boolean) {
        val current = gesture ?: return
        if (model.busy || reset != model.reset || !current.validFor(model.active) || !current.finish(inkOnly)) {
            abort()
            return
        }
        // DocumentPaneSession invokes dirty synchronously, before the stop barrier can run.
        clearInput()
        model.refresh()
        redraw(commit=true)
    }

    private fun finishForStop() {
        guard.cancel(SystemClock.uptimeMillis(),windowLost=true)
        lastCenter = null
        hover = null
        cursor.invalidate()
        finish(inkOnly=true)
    }

    private fun isPen(e: MotionEvent,i: Int) = e.getToolType(i) == TOOL_TYPE_STYLUS || e.getToolType(i) == TOOL_TYPE_ERASER
    private fun erasing(e: MotionEvent,i: Int) = e.getToolType(i) == TOOL_TYPE_ERASER ||
        e.buttonState and BUTTON_STYLUS_PRIMARY != 0 || model.active?.tools?.tool == Tool.ERASER

    override fun onHoverEvent(event: MotionEvent): Boolean {
        if (!isPen(event,0)) return super.onHoverEvent(event)
        val active = event.actionMasked != ACTION_HOVER_EXIT
        guard.hover(active,event.eventTime)
        if (guard.penId == null) {
            abort()
            lastCenter = null
        }
        hover = if (active) Vec2(event.x,event.y) else null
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
        if (model.busy || !surfaceReady) return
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
        val tool = if (erasing(e,i)) Tool.ERASER else pane.tools.tool
        val input = InkGesture(pane,tool,sheet.transform.world(screen),density,sheet.transform.scale)
        if (input.dragSelection) {
            // The moving front rectangle replaces the scene rectangle until UP or cancel.
            redraw(commit=true,hideSelection=true)
            frames.invalidate()
        } else if (framePending) {
            removeCallbacks(submitFrame)
            submitFrame.run()
        }
        drawSheet = sheet
        gesture = input
        painter.front.begin(++gestureId)
        if (tool == Tool.INK && e.pointerCount == 1 && e.actionMasked == ACTION_DOWN)
            predictor = MotionEventPredictor.newInstance(surface)
        sample(e,i,false)
    }

    private fun sample(e: MotionEvent,i: Int,end: Boolean) {
        val sheet = drawSheet ?: return
        val input = gesture ?: return
        if (!input.validFor(model.active)) {
            guard.cancel(e.eventTime)
            abort()
            return
        }
        val scale = sheet.transform.scale
        for (h in 0..e.historySize) {
            val p = point(e,i,if (h == e.historySize) -1 else h,sheet.transform,input.last)
            input.append(p)
        }
        if (end) {
            finish(inkOnly=false)
            return
        }

        val real = checkNotNull(input.last)
        val forecast = predictor?.let { pred ->
            if (e.pointerCount != 1) { predictor = null; return@let null }
            try {
                pred.record(e)
                pred.predict()?.let { predicted ->
                    try {
                        val p = point(predicted,0,-1,sheet.transform,real)
                        p.takeIf { it.timestampMs > real.timestampMs && (it.pos-real.pos).length()*scale < 80*density }
                    } finally { predicted.recycle() }
                }
            } catch (_: IllegalArgumentException) { predictor = null; null }
              catch (_: IllegalStateException) { predictor = null; null }
        }
        renderer?.renderFrontBufferedLayer(Segment(gestureId,sheet.transform,sheet.width,sheet.height,
            input.preview(forecast),painter.frame.dark && sheet.pdf == null))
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
            if (guard.penId != null) guard.cancel(e.eventTime)
            parent?.requestDisallowInterceptTouchEvent(true)
            taps.reset(e.eventTime)
            pinched = false
            panX = 0f
            lastCenter = null
        }
        if (!::model.isInitialized || action == ACTION_CANCEL || model.busy ||
            reset != model.reset || model.pages.isEmpty()) {
            guard.cancel(e.eventTime)
            abort()
            return true
        }

        val down = action == ACTION_DOWN || action == ACTION_POINTER_DOWN
        val up = action == ACTION_UP || action == ACTION_POINTER_UP
        val cancelled = e.flags and FLAG_CANCELED != 0
        if (down && !cancelled && isPen(e,i)) {
            // A new pen may take over a suppressed palm stream or a provisional finger stroke.
            abort()
            guard.penDown(e.getPointerId(i),e.eventTime)
            hover = null
            cursor.invalidate()
            start(e,i)
            return true
        }
        guard.penId?.let { id ->
            val idx = e.findPointerIndex(id)
            when (guard.penEvent(e.eventTime,idx,i,up,cancelled)) {
                PalmGuard.PenAction.CANCEL -> abort()
                PalmGuard.PenAction.FINISH -> sample(e,idx,true)
                PalmGuard.PenAction.SAMPLE -> sample(e,idx,false)
            }
            return true
        }

        val indices = 0 until e.pointerCount
        var major = 0f
        for (j in indices) {
            if (e.getTouchMajor(j) > major) major = e.getTouchMajor(j)
            for (h in 0 until e.historySize) {
                val size = e.getHistoricalTouchMajor(j,h)
                if (size > major) major = size
            }
        }
        if (!guard.allowTouch(action == ACTION_DOWN,e.eventTime,major,cancelled)) {
            abort()
            lastCenter = null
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
        if (gesture != null) {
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
