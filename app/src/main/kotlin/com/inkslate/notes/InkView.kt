package com.inkslate.notes

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.view.*
import android.view.MotionEvent.*
import android.widget.Button
import android.widget.FrameLayout
import androidx.core.view.isVisible
import androidx.input.motionprediction.MotionEventPredictor
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.findViewTreeLifecycleOwner
import com.inkslate.canvas.*
import com.inkslate.pdf.*
import kotlinx.coroutines.Dispatchers
import kotlin.math.*

/** UI thread owns the gesture. The graphics callback receives immutable segment copies. */
internal class InkView(context: Context,
    private val surface: SurfaceView,
    frames: MotionFrames? = null,
    createBuffers: ((SurfaceView, InkRenderer) -> InkBuffers)?
) : FrameLayout(context) {
    constructor(context: Context) : this(context, InkSurface(context), null, null)

    private lateinit var model: NotebookModel
    private lateinit var lifecycle: EditorLifecycle
    private val finishInput = { finishForStop() }

    private var lower = false
    private val zoom get() = if (model.immersive) null else model.rich?.zoom?.takeIf { it.enabled }
    private val peer get() = lifecycle.peer(this)
    // Both surfaces consume the same immutable samples on their own renderer threads.
    // Only the input owner ever edits the pane, queues a save or owns a predictor.
    private var mirrored: Sheet? = null
    private fun mirror(pane: DocumentPaneSession,preview: Preview,ink: Boolean) {
        if (gesture != null || !display.ready || reset != model.reset || zoom == null) return
        val sheet = display.frame.sheets.firstOrNull { it.pane === pane } ?: return endMirror()
        if (mirrored?.pane !== pane || mirrored?.transform != sheet.transform) {
            endMirror()
            overlay.clear()
            if (ink) display.begin()
            mirrored = sheet
        }
        paintPreview(sheet,preview,ink)
    }

    private fun endMirror(commit: Boolean = false, discardTrace: Boolean = false) {
        if (mirrored == null) return
        mirrored = null
        display.end(cancel=!commit || discardTrace)
        val restore = overlay.moving
        if (commit) overlay.handoff(display.lastSubmission) else overlay.clear()
        cursor.invalidate()
        if (commit || restore) redraw(commit=commit)
    }

    internal fun bind(notebook: NotebookModel,owner: EditorLifecycle,dock: Boolean = false) {
        model = notebook
        lifecycle = owner
        lower = dock
        laser = notebook.rich?.laser ?: LaserTrails()
        pdfWindow = PdfWindow(dock)
        showHover = model.settings.showHover
        pdfQuality = model.settings.pdfQuality
    }

    private var pageSource: Any? = null
    private var strip: PageStrip? = null
    private var requests: TileRequests<PdfTiles>? = null
    private lateinit var pdfWindow: PdfWindow
    private var plannedPdf: PdfTiles? = null
    private var plannedImages: SceneImages? = null
    private var pdfQuality = PdfQuality.HIGH

    private val retry = Button(context).apply {
        visibility = GONE
        text = "画布暂时不可用，点此重试"
        setOnClickListener { startSurface(retryRequested = true) }
    }
    internal val veil = ResizeVeil(context)
    internal val overlay = GestureOverlay(context,::overlayRecorded,::previewFailed)
    private val display = InkDisplay(this, {
        createBuffers?.invoke(surface,it) ?: HardwareInkBuffers(surface as InkSurface,it,veil)
    }, ::scenePresented) { paused ->
        if (paused) {
            veil.clear()
            finishForStop()
            retry.isVisible = true
        } else model.message = "画布绘制中断，正在恢复"
    }
    private var predictor: MotionEventPredictor? = null
    private var framePage: com.inkslate.storage.PageEntity? = null

    private fun isFrameCurrent(): Boolean {
        val page = if (reset == model.reset) anchor else model.index
        return framePage == model.pages.getOrNull(page) && display.frame.dark == model.dark &&
            display.frame.night == model.settings.pdfNight && display.frame.showExcerpts == model.settings.showExcerptFrames
    }

    private fun discardStaleCover() {
        if (veil.isVisible && !isFrameCurrent())
            veil.discardContent(model.dark,display.lastSubmission)
    }

    private fun scenePresented(generation: Long,id: Long) {
        // A committed callback may reach the UI thread before Compose updates this view.
        val stale = veil.isVisible && !isFrameCurrent()
        discardStaleCover()
        veil.presented(generation,id)
        overlay.presented(id)
        // A just-completed PDF preview can already have queued another transaction.
        // Replace its scene before InkDisplay schedules it, or the old theme/page
        // could otherwise receive a new ticket and expose the wrong pixels.
        if (stale && surfaceReady) syncViewport()
    }

    private fun overlayRecorded(editing: Boolean) {
        if (editing) redraw(commit=true) else display.end(cancel=true)
    }

    private fun previewFailed() {
        if (mirrored != null) endMirror() else abort()
        overlay.clear()
        model.message = "画布预览中断，请重试"
    }
    private val density = resources.displayMetrics.density
    private val guard = PalmGuard(density)
    private val gap = 12f*density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val doubleSlop = ViewConfiguration.get(context).scaledDoubleTapSlop
    private val motion = ViewportMotion(context,frames ?: WindowFrames(this))
    private class Tap(val page: String,val point: Vec2,val time: Long)
    private var fingerTap: Tap? = null
    private var brakedFling = false
    private var tr = ViewportTransform()
    private var anchor = 0
    private var reset = -1
    private var surfaceReady = false
    private var surfaceWidth = 0
    private var surfaceHeight = 0
    private var foreground = true
    private var owner: LifecycleOwner? = null
    private var pendingResize: Runnable? = null
    private var awaitingLayout = false
    private var lastResize: Long? = null
    private val screenLifecycle = object : DefaultLifecycleObserver {
        override fun onStop(owner: LifecycleOwner) {
            foreground = false
            stopSurface(keepSize=true)
        }
        override fun onStart(owner: LifecycleOwner) {
            foreground = true
            if (surfaceWidth > 0) bindSurface(surface.holder,surfaceWidth,surfaceHeight)
        }
    }

    private fun bindSurface(holder: SurfaceHolder, width: Int, height: Int) {
        val valid = width > 0 && height > 0 && holder.surface?.isValid == true
        if (!valid) return stopSurface()
        if (retry.isVisible) {
            surfaceWidth = width
            surfaceHeight = height
            return
        }
        if (surfaceReady || pendingResize != null || awaitingLayout) {
            if (width != surfaceWidth || height != surfaceHeight) resizeTo(width,height)
            if (awaitingLayout) startAfterLayout()
            return
        }
        surfaceWidth = width
        surfaceHeight = height
        if (!foreground || !isAttachedToWindow) return
        veil.cover(Frame(emptyList(),model.dark,-1),0,0,display.generation,display.lastSubmission)
        surfaceReady = true
        startSurface()
    }

    private fun resizeTo(w: Int,h: Int) {
        val now = SystemClock.uptimeMillis()
        val burst = lastResize?.let { now-it < 100L } == true
        lastResize = now
        if (surfaceReady) stopSurface(resizing=true)
        else veil.extend()
        surfaceWidth = w
        surfaceHeight = h
        awaitingLayout = !burst
        pendingResize?.let { removeCallbacks(it) }
        pendingResize = null
        if (!burst) return
        val task = object : Runnable {
            override fun run() {
                if (pendingResize !== this) return
                pendingResize = null
                startAfterLayout()
            }
        }
        pendingResize = task
        postDelayed(task,100L)
    }

    private fun startAfterLayout() {
        awaitingLayout = false
        if (!foreground || !isAttachedToWindow || width <= 0 || height <= 0 ||
            surfaceWidth <= 0 || surfaceHeight <= 0 || surface.holder.surface?.isValid != true) return
        surfaceReady = true
        startSurface()
    }

    override fun onLayout(changed: Boolean,left: Int,top: Int,right: Int,bottom: Int) {
        super.onLayout(changed,left,top,right,bottom)
        // The AndroidX constructor reads the child dimensions, not the parent's measure spec.
        if (awaitingLayout) startAfterLayout()
    }

    private fun startSurface(retryRequested: Boolean = false) {
        if (!foreground || !surfaceReady || !isAttachedToWindow) return
        if (!retryRequested && retry.isVisible) return
        retry.isVisible = false
        // The AndroidX constructor may immediately draw on a valid Surface.
        syncViewport()
        display.start(retryRequested)
    }
    private val surfaceEvents = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) { display.invalidate() }
        override fun surfaceChanged(holder: SurfaceHolder,format: Int,width: Int,height: Int) =
            bindSurface(holder, width, height)
        override fun surfaceDestroyed(holder: SurfaceHolder) = stopSurface()
    }

    private fun stopSurface(keepSize: Boolean = false,resizing: Boolean = false) {
        pendingResize?.let { removeCallbacks(it) }
        pendingResize = null
        awaitingLayout = false
        if (!resizing) {
            lastResize = null
            veil.clear()
        }
        stopMotion()
        surfaceReady = false
        // A jump may already have retired the old page's image and PDF windows.
        val old = if (resizing && !isFrameCurrent()) Frame(emptyList(),model.dark,-1) else display.frame
        val generation = display.generation
        display.stop {
            finishForStop()
            if (resizing) {
                veil.cover(old,surfaceWidth,surfaceHeight,generation,display.lastSubmission)
                discardStaleCover()
            }
        }
        if (!keepSize) {
            surfaceWidth = 0
            surfaceHeight = 0
        }
        retry.isVisible = false
        releaseWindows()
    }

    internal fun pageChanged(id: String) {
        if (veil.isVisible) veil.discardContent(model.dark,display.lastSubmission)
        if (!surfaceReady || display.frame.sheets.none { it.pane?.pageId == id }) return
        overlay.checkHandoff(model.rich?.crop)
        // The input owner and its magnifier already submit a final commit. Redraw
        // an idle comparison camera immediately, even before Compose's next frame.
        if (model.document?.paired == true && gesture == null && mirrored == null) redraw()
    }

    internal fun excerptsChanged() {
        if (veil.isVisible) veil.discardContent(model.dark,display.lastSubmission)
        if (surfaceReady && reset == model.reset) redraw()
    }

    internal fun replanPdf() {
        if (surfaceReady && model.pdf != null) redraw()
    }

    internal fun releaseWindows() {
        requests?.clear()
        plannedPdf?.release(pdfWindow)
        plannedPdf = null
        plannedImages?.release(pdfWindow)
        plannedImages = null
    }
    private var showHover = false
    private var hover: Vec2? = null
    private var hoverDot = false
    private var hoverEraser = false
    private var hoverSide = false
    private lateinit var laser: LaserTrails
    private fun redrawLaser() {
        cursor.invalidate()
        peer?.cursor?.invalidate()
    }
    private val excerpt = ExcerptOverlay()
    private val feedback = ScribbleFeedback()
    private fun flashErase(page: String, point: Vec2) {
        feedback.show(page,point)
        cursor.invalidate()
    }
    private var captureStart: Pair<Sheet,Vec2>? = null
    private var sidePressedAt: Long? = null
    private val boardPosition = BoardPosition(density)
    private val cursor: View = object : View(context) {
        private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xff3689ef.toInt()
            strokeWidth = 1.6f*density
            style = Paint.Style.STROKE
        }
        private val eraser = Paint(pen).apply { strokeWidth = 2f*density }
        private fun drawRange(canvas: Canvas,p: Vec2,radius: Float,sheet: Sheet) {
            eraser.color = if (this@InkView.display.frame.darkInkAt(sheet,p)) 0xffffbf72.toInt() else 0xffad410a.toInt()
            canvas.drawCircle(p.x,p.y,radius*sheet.transform.scale,eraser)
        }
        override fun onDraw(canvas: Canvas) {
            if (!lower && excerpt.draw(canvas,this@InkView.display.frame,density)) postInvalidateOnAnimation()
            if (!lower) zoom?.draw(canvas,density)
            if (canScrub()) scroller.draw(canvas,anchor,model.pages.size,zoom?.target)
            if (laser.draw(canvas,this@InkView.display.frame,density)) postInvalidateOnAnimation()
            if (feedback.draw(canvas,this@InkView.display.frame,density)) postInvalidateOnAnimation()
            if (!lower && model.infinite && !model.immersive)
                boardPosition.draw(canvas)
            val guide = this@InkView.overlay.preview as? Preview.Trace
            val tip = guide?.eraserTip
            val target = drawSheet ?: mirrored
            if (tip != null && target != null) {
                drawRange(canvas,target.transform.screen(tip),guide.style.pen.width*.5f,target)
            } else hover?.let { p ->
                val sheet = hitSheet(p)
                val tools = sheet?.pane?.tools ?: model.active?.tools
                val erasing = hoverEraser || if (hoverSide) model.settings.side == SideAction.ERASE
                    else tools?.tool == Tool.ERASER
                if (erasing) {
                    if (sheet != null && tools != null) drawRange(canvas,p,tools.eraserRadius,sheet)
                } else if (hoverDot) canvas.drawCircle(p.x,p.y,3f*density,pen)
            }
        }
    }
    private val scroller = FastScroller(cursor) {
        model.desk?.let { it.paired && it.orientation==SplitOrientation.VERTICAL } == true
    }

    private fun canScrub() = !lower && surfaceReady && display.ready && !model.infinite && model.continuous &&
        model.pages.size>=4 && !model.immersive && !model.busy && !lifecycle.writing &&
        gesture==null && mirrored==null && zoom?.moving!=true && model.rich?.capturing!=true &&
        model.rich?.draft==null && model.rich?.crop==null && model.rich?.placingText!=true &&
        model.active?.let { it.tools.tool!=Tool.LASSO || it.selected.isEmpty() }!=false

    private fun clearHover() {
        sidePressedAt = null
        if (hover == null) return
        hover = null
        cursor.invalidate()
    }

    // A stylus entering the other SurfaceView can arrive without HOVER_EXIT on
    // this one. End the previous hover while retaining PalmGuard's cooldown.
    private fun releaseHover(now: Long) {
        if (guard.hoverActive) guard.hover(false,now)
        clearHover()
    }
    private var drawSheet: Sheet? = null
    private var gesture: InkGesture? = null
    private var tapeTap: TapeElement? = null
    private var holdOrigin: Vec2? = null
    private var textTap: Pair<String,Long>? = null
    private val hold = Runnable {
        val input = gesture ?: return@Runnable
        val sheet = drawSheet ?: return@Runnable
        if (surfaceReady && !model.busy && reset == model.reset && model.settings.holdToShape &&
            input.validFor(model.sessionAt(anchor)) && input.hold()) {
            predictor = null
            showPreview(sheet,input.preview(null))
        }
    }
    private val taps = TapSequence(slop)
    private var lastCenter: Vec2? = null
    private var distance = 0f
    private var panX = 0f
    private var pinched = false
    private var scaling = false

    init {
        addView(surface,LayoutParams(-1,-1))
        addView(veil,LayoutParams(-1,-1))
        addView(overlay,LayoutParams(-1,-1))
        addView(cursor,LayoutParams(-1,-1))
        addView(retry, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        isClickable = true
    }
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        lifecycle.bind(this,lower,finishInput)
        owner = findViewTreeLifecycleOwner()
        foreground = owner?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) != false
        owner?.lifecycle?.addObserver(screenLifecycle)
        fun current(pdf: PdfTiles) = surfaceReady && model.pdf?.tiles === pdf && reset == model.reset
        requests = TileRequests(Dispatchers.Main.immediate, PdfTiles::load,
            current = PdfTiles::isCurrent,
            invalidate = { if (current(it)) display.invalidate() },
            failed = { pdf, e ->
                if (current(pdf)) {
                    if (e is OutOfMemoryError && pdf.reduceMemory()) {
                        model.document?.pdfReduced(lifecycle)
                        model.message = "内存不足，已降低 PDF 显示清晰度"
                    } else model.message = "PDF 局部渲染失败，请调整缩放或清晰度后重试"
                }
            })
        surface.holder.addCallback(surfaceEvents)
        bindSurface(surface.holder, surface.width, surface.height)
    }

    override fun onDetachedFromWindow() {
        owner?.lifecycle?.removeObserver(screenLifecycle)
        owner = null
        stopSurface()
        requests?.close()
        requests = null
        lifecycle.unbind(this)
        lifecycle.detach(finishInput)
        surface.holder.removeCallback(surfaceEvents)
        super.onDetachedFromWindow()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!::model.isInitialized) return
        if (!hasWindowFocus) finishForStop() else syncViewport()
    }

    private fun syncViewport() {
        if (width <= 0 || height <= 0 || model.pages.isEmpty()) return
        if (reset != model.reset) update(model.revision, model.dark) else redraw()
    }

    override fun onSizeChanged(w: Int,h: Int,oldw: Int,oldh: Int) {
        super.onSizeChanged(w,h,oldw,oldh)
        if (::model.isInitialized && !lower) model.rich?.excerptBar = null
        if (!::model.isInitialized) return
        stopMotion()
        // This parent may resize before its MATCH_PARENT SurfaceView dispatches surfaceChanged.
        if (w <= 0 || h <= 0) return stopSurface()
        if (!retry.isVisible && (surfaceReady || pendingResize != null || awaitingLayout) &&
            (w != surfaceWidth || h != surfaceHeight)) resizeTo(w,h)
        if (model.pages.isEmpty()) return
        if (!lower && oldw > 0 && oldh > 0 && reset == model.reset && anchor in model.pages.indices) {
            tr = if (model.infinite) tr.pan(Vec2((w-oldw)*.5f,(h-oldh)*.5f))
                else layoutForBook().reflow(anchor,Vec2(oldw.toFloat(),oldh.toFloat()),tr)
        } else fit()
        redraw()
    }

    fun update(revision: Int, dark: Boolean, hoverEnabled: Boolean = model.settings.showHover,
               quality: PdfQuality = model.settings.pdfQuality,night: PdfNight = model.settings.pdfNight,
               showExcerpts: Boolean = model.settings.showExcerptFrames) {
        if (!showExcerpts) model.rich?.excerptBar = null
        discardStaleCover()
        if (model.busy || reset != model.reset) stopMotion()
        if (!canScrub()) {
            if (scroller.dragging) stopMotion() else scroller.hide()
        }
        overlay.checkHandoff(model.rich?.crop)
        showHover = hoverEnabled
        // A stationary stylus can switch tools. Only a fresh hover may restore a disabled dot.
        if (hover != null) {
            if (!showHover) hoverDot = false
            cursor.invalidate()
        }
        val changed = pdfQuality != quality
        if (changed) {
            pdfQuality = quality
            requests?.clear()
        }
        if (width == 0 || height == 0 || model.pages.isEmpty()) return
        if (reset != model.reset) {
            guard.cancel(SystemClock.uptimeMillis())
            clearHover()
            endMirror()
            overlay.clear()
            abort(restore=false)
            laser.clear()
            feedback.clear()
            textTap = null
            fit()
            redraw()
            return
        }
        if (gesture?.validFor(model.sessionAt(anchor)) == false ||
            (gesture != null && gesture?.cropMode != model.rich?.crop)) {
            guard.cancel(SystemClock.uptimeMillis())
            abort()
        }
        if (changed || display.frame.night != night || display.frame.showExcerpts != showExcerpts || display.needsScene(revision, dark)) redraw()
    }

    private fun layoutForBook(): PageLayout {
        if (pageSource !== model.pages) {
            pageSource = model.pages
            strip = PageStrip(model.pages.map { Vec2(it.totalW, it.totalH) })
        }
        val page = model.pages[anchor]
        return PageLayout(Vec2(width.toFloat(),height.toFloat()),Vec2(page.totalW,page.totalH),
            gap,model.continuous,model.pages.lastIndex,strip)
    }
    private fun fit() {
        val recreate = reset == -1
        reset = model.reset
        anchor = model.index
        val layout = layoutForBook()
        val pane = model.active
        val oldSize = pane?.viewportSize
        tr = when {
            lower -> zoom?.transform(layout.window) ?: ViewportTransform()
            model.infinite && recreate && oldSize != null -> pane.viewport.pan((layout.window-oldSize)*.5f)
            model.infinite -> InfiniteCanvas.home(layout.window)
            recreate && oldSize != null -> layout.reflow(anchor,oldSize,pane.viewport)
            else -> layout.fit(anchor)
        }
    }

    internal fun stopMotion() {
        if (motion.tracking || scroller.dragging) guard.cancel(SystemClock.uptimeMillis())
        motion.stop()
        fingerTap = null
        scroller.hide()
    }

    fun resetViewport() {
        if (lower || model.infinite || model.busy || !surfaceReady || reset != model.reset) return
        animateTo(layoutForBook().fit(anchor))
    }

    private fun animateTo(destination: ViewportTransform) {
        model.rich?.excerptBar = null
        stopMotion()
        val initial = tr
        val expected = reset
        val page = anchor
        motion.interpolate { fraction ->
            if (!surfaceReady || reset!=expected || model.reset!=expected || page!=anchor) return@interpolate false
            tr = if (fraction>=1f) destination else ViewportTransform(
                (initial.scale+(destination.scale-initial.scale)*fraction).coerceIn(
                    min(initial.scale,ViewportTransform.MIN),ViewportTransform.MAX),
                initial.offset+(destination.offset-initial.offset)*fraction,extended=model.infinite)
            redraw()
            true
        }
    }

    private fun applyDestination(layout: PageLayout) {
        val state = model.rich ?: return
        val pane = model.sessionAt(anchor) ?: return
        state.highlight?.takeIf { surfaceReady && it.first == pane.pageId }?.let { (_,rect) ->
            val area = model.pages[anchor].pdfRect.excerptArea(rect)
            val scale = minOf(layout.window.x*.8f/area.width,layout.window.y*.75f/area.height)
                .coerceIn(layout.fitScale,ViewportTransform.MAX)
            animateTo(layout.centered(anchor,ViewportTransform(scale,layout.window*.5f-area.center*scale)))
            state.highlight = null
            excerpt.flash(pane.pageId,area)
        }
        if (model.infinite) state.boardView?.let {
            tr = if (it == BoardView.CONTENT) InfiniteCanvas.fit(layout.window,pane.scene)
                else InfiniteCanvas.home(layout.window)
            state.boardView = null
        }
        state.focusCard?.let { item ->
            state.focusCard = null
            val scale = minOf(layout.window.x*.8f/item.bounds.width,layout.window.y*.75f/item.bounds.height)
                .coerceIn(ViewportTransform.MIN,ViewportTransform.MAX)
            val target = ViewportTransform(scale,layout.window*.5f-item.bounds.center*scale)
            tr = if (model.infinite) target else layout.centered(anchor,target)
        }
        val (pageId,number) = state.focusText ?: return
        if (pageId != pane.pageId) return
        state.focusText = null
        val text = pane.scene.elements.filterIsInstance<TextElement>().getOrNull(number) ?: return
        val center = layout.window*.5f
        val scale = if (model.infinite) minOf(1f,layout.window.x*.8f/max(text.bounds.width,1f))
            .coerceIn(.15f,12f) else max(tr.scale,layout.fitScale)
        val target = ViewportTransform(scale,center-text.bounds.center*scale)
        tr = if (model.infinite) target else layout.centered(anchor,target)
    }

    // UI thread only. A camera change must never change coordinates midway through a stroke.
    private fun syncDock() {
        if (!lower || !surfaceReady || zoom == null || width<=0 || height<=0) return
        val view = zoom?.transform(Vec2(width.toFloat(),height.toFloat())) ?: return
        if (reset != model.reset) return syncViewport()
        if (tr != view || model.pages.getOrNull(anchor)?.id != zoom?.pageId) {
            if (gesture != null) finishForStop()
            if (overlay.waiting) overlay.clear()
            redraw()
        }
    }

    private fun redraw(commit: Boolean = false) {
        if (width <= 0 || height <= 0 || anchor !in model.pages.indices || reset != model.reset) return
        val reader = zoom
        if (lower) {
            if (reader == null) return
            val page = reader.pageId ?: return
            if (model.pages[anchor].id != page) {
                val newIndex = model.pages.indexOfFirst { it.id == page }
                if (newIndex < 0) return
                anchor = newIndex
            }
        }
        val layout = layoutForBook()
        if (lower) {
            tr = reader?.transform(layout.window) ?: return
            peer?.cursor?.invalidate()
        } else {
            applyDestination(layout)
            if (reader != null) {
                val paper = layout.paper.takeUnless { model.infinite }
                val page = model.pages[anchor].id
                val travel = reader.align(page,tr,layout.window,paper)
                if (travel.length() > .01f) {
                    tr = if (model.infinite) tr.pan(travel) else layout.centered(anchor,tr.pan(travel))
                    reader.align(page,tr,layout.window,paper)
                }
            }
        }
        if (!lower) {
            model.zoomPercent = if (model.infinite) null else zoomLabel(tr.scale,layout.fitScale)
            if (model.infinite) boardPosition.update(tr,layout.window)
        }
        val sheets = mutableListOf<Sheet>()
        val images = model.rich?.images
        val needs = mutableMapOf<String,Int>()
        val radius = if (!lower && model.continuous) 2 else 0
        val visiblePages = (anchor-radius..anchor+radius).mapNotNull { i ->
            val page = model.pages.getOrNull(i) ?: return@mapNotNull null
            val local = if (model.infinite || lower) tr else layout.relative(anchor,i,tr)
            if (model.infinite || local.offset.y < height && local.offset.y + page.totalH * local.scale > 0)
                i to local else null
        }.sortedBy { abs(it.first - anchor) }
        val tiles = model.pdf?.tiles
        val request = if (surfaceReady && tiles != null) {
            // The peer can synchronize its camera before Compose updates its local
            // revision. Never let that stale value retire the new plan for both views.
            tiles.setQuality(model.settings.pdfQuality)
            val regions = visiblePages.mapNotNull { (i, local) ->
                model.pages[i].planned().viewport(local,width,height)
            }
            plannedPdf = tiles
            tiles.request(regions,width,height,pdfWindow,split=reader!=null || model.document?.paired==true) { offset ->
                // A camera looking exclusively at the margin needs no PDFium work.
                val index = anchor + offset
                if (regions.isEmpty() && model.pages[anchor].sourcePdfPageIndex != null ||
                    visiblePages.any { it.first == index }) null else model.pages.getOrNull(index)?.planned()
            }
        } else null
        val keys = request?.visible.orEmpty()
        for ((i, local) in visiblePages) {
            val page = model.pages.getOrNull(i) ?: continue
            val pane = model.sessionAt(i)
            if (!lower) {
                pane?.viewport = local
                pane?.viewportSize = layout.window
            }
            val pdf = tiles?.takeIf { page.sourcePdfPageIndex != null }
            val visible = Bounds.of(listOf(local.world(Vec2(0f,0f)),local.world(layout.window)))
            page.backgroundAssetName?.let { name ->
                // Fill may crop the long side. SceneImages caps resolution by its shared budget.
                val overscan = if (page.backgroundMode == BackgroundMode.FILL) 2f else 1f
                val edge = ceil(max(page.width,page.height)*local.scale*overscan).toInt()
                needs[name] = max(edge,needs[name] ?: 0)
            }
            for (photo in pane?.scene?.images.orEmpty()) {
                if (photo.bounds.intersects(visible)) {
                    val edge = ceil(max(photo.width,photo.height)*local.scale).toInt()
                    needs[photo.assetName] = max(edge,needs[photo.assetName] ?: 0)
                }
            }
            val showSelection = !overlay.hides(pane)
            val hiddenId = if (showSelection) null else (overlay.preview as? Preview.Object)?.element?.id
            val hiddenIds = if (showSelection) emptySet() else (overlay.preview as? Preview.Rotate)?.ids.orEmpty()
            val crop = if (i == anchor) model.rich?.crop else null
            val pose = if (showSelection && crop == null) pane?.selectionFrame() else null
            sheets.add(Sheet(pane,local,page.totalW,page.totalH,PageTemplate.valueOf(page.template),
                if (showSelection) pane?.selectionBounds() else null,model.isDamaged(i),
                pdf,keys.filter { it.page == page.sourcePdfPageIndex },model.infinite,images,
                if (showSelection) pane?.selectedBox() else null,hiddenId,crop,pose,hiddenIds,density,
                page.backgroundAssetName,page.backgroundMode,page.margins,page.width,page.height,
                if (!model.settings.showExcerptFrames) emptyList() else
                    page.sourcePdfPageIndex?.let { model.document?.excerpts?.get(it) }.orEmpty()))
        }
        if (surfaceReady && images != null && !scaling && !(lower && peer?.scaling == true) && !overlay.movingNow) {
            plannedImages = images
            images.plan(pdfWindow,needs)
        }
        discardStaleCover()
        framePage = model.pages[anchor]
        display.update(Frame(sheets,model.dark,model.revision,model.settings.pdfNight,model.settings.showExcerptFrames), commit)
        overlay.updateColors(display.frame)
        cursor.invalidate()
        if (tiles != null && request != null)
            requests?.submit(tiles, keys, request.overscan + request.prefetch, request.generation)
        else requests?.clear()
        if (!lower && reader != null) peer?.syncDock()
    }

    private fun clearInput(commit: Boolean = false) {
        peer?.let {
            if (commit && it.mirrored == null) it.syncViewport()
            else it.endMirror(commit,discardTrace=gesture?.erasedByScribble == true)
        }
        removeCallbacks(hold)
        holdOrigin = null
        gesture = null
        tapeTap = null
        drawSheet = null
        predictor = null
        cursor.invalidate()
    }

    private fun abort(restore: Boolean = true) {
        endScaling(restore)
        captureStart = null
        excerpt.preview = null
        cursor.invalidate()
        gesture?.let {
            overlay.clear()
            if (it.laser) {
                laser.finish(cancel=true)
                redrawLaser()
            }
            it.cancel()
            clearInput()
            if (!it.laser) display.end(cancel = true)
            if (it.dragSelection && restore) redraw()
        }
        // Async page loads or dark-mode changes may have arrived during a stroke.
        if (restore && ::model.isInitialized && reset == model.reset &&
            display.needsScene(model.revision, model.dark)) redraw()
    }

    private fun finish(inkOnly: Boolean) {
        val current = gesture ?: return
        // A stop, lost focus or bad UP is not authority to toggle a mask or write a dot.
        if (inkOnly && tapeTap != null) return abort()
        if (current.laser) {
            laser.finish(cancel=inkOnly)
            current.cancel()
            clearInput()
            redrawLaser()
            return
        }
        if (model.busy || reset != model.reset || !current.validFor(model.sessionAt(anchor)) || !current.finish(inkOnly)) {
            abort()
            return
        }
        if (current.tool == Tool.LASSO && current.pane.selected.isNotEmpty() && current.pane.tools.tool != Tool.LASSO)
            model.setTools(current.pane.tools.copy(tool=Tool.LASSO))
        // DocumentPaneSession invokes dirty synchronously, before the stop barrier can run.
        display.end(cancel = current.erasedByScribble)
        if (current.erasedByScribble) {
            val tip = checkNotNull(current.last).pos
            flashErase(current.pane.pageId,tip)
            if (zoom != null) peer?.flashErase(current.pane.pageId,tip)
        }
        if (inkOnly) overlay.clear() else overlay.handoff(display.lastSubmission)
        model.refresh()
        clearInput(commit=true)
        redraw(commit=true)
    }

    private fun finishForStop() {
        stopMotion()
        endMirror()
        captureStart = null
        excerpt.preview = null
        guard.cancel(SystemClock.uptimeMillis(),windowLost=true)
        taps.reset(SystemClock.uptimeMillis())
        lastCenter = null
        distance = 0f
        panX = 0f
        pinched = false
        endScaling(surfaceReady)
        clearHover()
        textTap = null
        if (!lower) zoom?.release(cancel=true)
        if (peer?.gesture?.laser != true) laser.clear()
        feedback.clear()
        redrawLaser()
        finish(inkOnly=true)
        overlay.clear()
        peer?.overlay?.takeIf { it.waiting }?.clear()
    }

    private fun isPen(e: MotionEvent,i: Int) = e.getToolType(i) == TOOL_TYPE_STYLUS || e.getToolType(i) == TOOL_TYPE_ERASER

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (::model.isInitialized && event.actionButton == BUTTON_STYLUS_PRIMARY && isPen(event,0)) {
            // Some pens deliver a button transition without another HOVER_MOVE.
            if (hover != null) {
                hoverSide = event.actionMasked == ACTION_BUTTON_PRESS
                cursor.invalidate()
            }
            if (event.actionMasked == ACTION_BUTTON_PRESS) sidePressedAt = event.eventTime.takeIf { guard.penId == null }
            if (event.actionMasked == ACTION_BUTTON_RELEASE) {
                // Only a click locks the eraser. A held preview, pen down or exit is temporary.
                val pressed = sidePressedAt
                sidePressedAt = null
                val click = pressed != null && (model.settings.side != SideAction.ERASE ||
                    event.eventTime-pressed in 0L until ViewConfiguration.getLongPressTimeout().toLong())
                if (click && guard.penId == null && !model.busy && model.desk?.locked != true) {
                    model.desk?.focus(model)
                    model.active?.let { model.setTools(model.sideTools(it.tools,true)) }
                }
            }
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    override fun onHoverEvent(event: MotionEvent): Boolean {
        if (!isPen(event,0)) return super.onHoverEvent(event)
        val active = event.actionMasked != ACTION_HOVER_EXIT
        if (active) peer?.releaseHover(event.eventTime)
        // Always update palm rejection and its cooldown, even with the overlay hidden.
        guard.hover(active,event.eventTime)
        if (guard.penId == null) {
            abort()
            lastCenter = null
        }
        if (active && guard.penId == null && event.x.isFinite() && event.y.isFinite()) {
            hover = Vec2(event.x, event.y)
            hoverDot = showHover
            hoverEraser = event.getToolType(0) == TOOL_TYPE_ERASER
            hoverSide = event.buttonState and BUTTON_STYLUS_PRIMARY != 0
            cursor.invalidate()
        } else clearHover()
        return true
    }

    private fun point(e: MotionEvent,i: Int,h: Int,transform: ViewportTransform,prev: StrokePoint?): StrokePoint? {
        fun axis(code: Int) = if (h < 0) e.getAxisValue(code,i) else e.getHistoricalAxisValue(code,i,h)
        val x = if (h < 0) e.getX(i) else e.getHistoricalX(i,h)
        val y = if (h < 0) e.getY(i) else e.getHistoricalY(i,h)
        if (!x.isFinite() || !y.isFinite()) return null
        val v = transform.world(Vec2(x,y))
        if (!v.writable()) return null
        val tilt = axis(AXIS_TILT).takeIf { it.isFinite() }?.coerceIn(0f,1.57f) ?: 0f
        val angle = axis(AXIS_ORIENTATION).takeIf { it.isFinite() } ?: 0f
        val pressure = if (h < 0) e.getAxisValue(AXIS_PRESSURE,i) else e.getHistoricalPressure(i,h)
        val p = if (isPen(e,i) && pressure > 0f) pressure.coerceAtMost(1.5f)
            else (prev?.pressure ?: .48f)*.75f + .12f
        return StrokePoint(v.x,v.y,p,sin(angle)*tilt,-cos(angle)*tilt,
            if (h < 0) e.eventTime else e.getHistoricalEventTime(h))
    }
    private fun hitSheet(screen: Vec2) = display.frame.sheets.firstOrNull {
        it.pane != null && (it.infinite || it.transform.world(screen) in Bounds(0f,0f,it.width,it.height))
    }

    private fun turnSheet(screen: Vec2): Sheet? {
        if (model.rich?.capturing == true || model.rich?.crop != null) return null
        return display.frame.sheets.lastOrNull {
            it.pane?.tools?.tool == Tool.LASSO &&
                it.pose?.hitTurn(it.transform.world(screen),density/it.transform.scale) == true
        }
    }

    private fun takeZoom(screen: Vec2,pen: Boolean) =
        !lower && turnSheet(screen) == null && zoom?.take(screen,16*density,pen) == true

    private fun focusSheet(sheet: Sheet,pane: DocumentPaneSession): Boolean {
        if (model.sessionAt(anchor) === pane) return true
        val target = model.pages.indexOfFirst { it.id == pane.pageId }
        if (target < 0 || model.sessionAt(target) !== pane) return false
        anchor = target
        tr = sheet.transform
        model.focus(target,reset)
        return true
    }

    private fun boxAt(pane: DocumentPaneSession,world: Vec2,scale: Float): BoxElement? {
        val slop = 5f*density/scale
        return pane.visible(Bounds(world.x,world.y,world.x,world.y).expand(slop))
            .asReversed().filterIsInstance<BoxElement>().firstOrNull { it.hit(world,slop) }
    }

    private fun toggleTape(pane: DocumentPaneSession,item: TapeElement) {
        fingerTap = null
        textTap = null
        if (pane.element(item.id) !== item) return
        pane.updateElement(item.copy(revealed=!item.revealed))
        model.refresh()
        // A tap can beat the other surface's first acknowledgment of the drawn tape.
        peer?.let {
            it.overlay.checkHandoff(model.rich?.crop)
            it.syncViewport()
        }
    }

    private fun tap(sheet: Sheet,world: Vec2,time: Long): Boolean {
        if (!world.writable()) return false
        val pane = sheet.pane ?: return false
        val state = model.rich ?: return false
        if (state.crop != null || pane.tools.tool == Tool.ERASER) return false
        val item = boxAt(pane,world,sheet.transform.scale)
        if ((state.placingText || item != null) && !focusSheet(sheet,pane)) return false
        if (state.placingText) {
            model.beginText(pane,world,item as? TextElement)
            return true
        }
        if (item is TapeElement) {
            // Writing streams arbitrate at DOWN. A selected handle always owns its drag.
            if (gesture != null) return false
            toggleTape(pane,item)
            redraw()
            return true
        }
        if (item is ExcerptCardElement && model.desk != null) {
            if (pane.tools.tool == Tool.LASSO && item.id !in pane.selected) model.selectElement(pane,item.id)
            else {
                // A pen tap is still a provisional trace. Discard it before the
                // workspace drains every input owner for the return jump.
                abort()
                model.desk?.follow(model,item)
            }
            return true
        }
        val last = textTap
        textTap = null
        if (item is TextElement) {
            val task = item.taskAt(world)
            if (task != null) {
                pane.updateElement(item.toggle(task))
                model.refresh()
                return true
            }
            if (last?.first == item.id && time-last.second in 1..350) model.beginText(pane,world,item)
            else {
                textTap = item.id to time
                if (pane.tools.tool == Tool.LASSO) model.selectElement(pane,item.id)
            }
            return true
        }
        if (item != null && pane.tools.tool == Tool.LASSO) {
            model.selectElement(pane,item.id)
            return true
        }
        return false
    }

    private fun start(e: MotionEvent,i: Int) {
        if (model.busy || !surfaceReady || !display.ready || lower && zoom == null) return
        val screen = Vec2(e.getX(i),e.getY(i))
        val sheet = turnSheet(screen) ?: hitSheet(screen) ?: return
        val pane = sheet.pane ?: return
        if (!focusSheet(sheet,pane)) return
        val held = isPen(e,i) && e.buttonState and BUTTON_STYLUS_PRIMARY != 0
        val temporary = if (held) model.sideTools(pane.tools,false) else pane.tools
        val tool = if (e.getToolType(i) == TOOL_TYPE_ERASER) Tool.ERASER else temporary.tool
        if (!lower && model.rich?.capturing == true) {
            if (model.pages[anchor].sourcePdfPageIndex == null || sheet.transform.world(screen) !in sheet.pdfRect)
                model.message = "请在 PDF 原页上框选"
            else captureStart = sheet to screen
            return
        }
        val start = sheet.transform.world(screen)
        if (!start.writable()) {
            model.message = "已到画布边界，请放大或回到原点"
            return
        }
        val input = InkGesture(pane,tool,start,density,sheet.transform.scale,model.rich?.crop,
            temporary.preset,model.settings.writing)
        drawSheet = sheet
        gesture = input
        if (tool != Tool.ERASER && !input.onHandle && pane.scene.tapes.isNotEmpty() &&
            input.cropMode == null && model.rich?.placingText != true) {
            val mask = boxAt(pane,start,sheet.transform.scale) as? TapeElement
            tapeTap = mask?.takeIf { !input.dragSelection || it.id in pane.selected }
        }
        if (input.laser) laser.begin(pane.pageId,temporary.preset) else if (input.frontInk) display.begin()
        if (input.frontInk && e.pointerCount == 1 && e.actionMasked == ACTION_DOWN) {
            // Prediction is optional when a display is changing or not yet associated.
            predictor = try { MotionEventPredictor.newInstance(surface) }
            catch (_: UnsupportedOperationException) { null }
            catch (_: IllegalStateException) { null }
        }
        sample(e,i,false)
    }

    private fun sample(e: MotionEvent,i: Int,end: Boolean) {
        captureStart?.let { (sheet,origin) ->
            val tr = sheet.transform
            fun normalized(v: Vec2): Vec2 {
                val world = tr.world(v)
                return sheet.pdfRect.excerptPoint(world)
            }
            val point = Vec2(e.getX(i),e.getY(i))
            val rect = Bounds.of(listOf(normalized(origin),normalized(point)))
            excerpt.preview = Bounds.of(sheet.pdfRect.excerptArea(rect).corners.map(tr::screen))
            if (end) {
                val area = requireNotNull(excerpt.preview)
                captureStart = null
                excerpt.preview = null
                model.rich?.capturing = false
                if (area.width > slop && area.height > slop)
                    model.desk?.captured(model,model.pages[anchor],rect)
                else model.message = "框选区域太小，请重新框选"
            }
            cursor.invalidate()
            return
        }
        val sheet = drawSheet ?: return
        val input = gesture ?: return
        if (!input.validFor(model.sessionAt(anchor))) {
            guard.cancel(e.eventTime)
            abort()
            return
        }
        val scale = sheet.transform.scale
        for (h in 0..e.historySize) {
            // The explicit overview may include coordinates outside the M1 file format.
            // Keep only real in-range samples and never clamp a stroke into a false edge.
            val p = point(e,i,if (h == e.historySize) -1 else h,sheet.transform,input.last)
                ?: return finish(inkOnly=true)
            input.append(p)
            if (input.laser) laser.add(p.pos)
            if (!end && input.canHold && model.settings.holdToShape &&
                holdOrigin?.let { (it-p.pos).length()*scale <= 9f*density } != true) {
                removeCallbacks(hold)
                holdOrigin = p.pos
                postDelayed(hold,400L)
            }
        }
        tapeTap?.let { tape ->
            // Buffer the few samples in the tap slop. If writing wins, the very first
            // live packet still starts at DOWN. If a tap wins, no dot ever reaches front.
            if (input.shortTap()) {
                if (end) {
                    if (!brakedFling) toggleTape(input.pane,tape)
                    abort()
                }
                return
            }
            tapeTap = null
        }
        if (end) {
            if (brakedFling && !isPen(e,i) && input.shortTap()) return abort()
            if (!input.laser && input.tool != Tool.ERASER && (input.editedId == null || sheet.selectedBox is TextElement || sheet.selectedBox is ExcerptCardElement) &&
                input.shortTap() &&
                tap(sheet,checkNotNull(input.last).pos,e.eventTime)) {
                abort()
                return
            }
            if (overlay.movingNow) showPreview(sheet,input.preview(null))
            finish(inkOnly=false)
            return
        }
        if (input.laser) { redrawLaser(); return }

        val real = checkNotNull(input.last)
        val forecast = predictor?.let { pred ->
            if (e.pointerCount != 1) { predictor = null; return@let null }
            try {
                pred.record(e)
                pred.predict()?.let { predicted ->
                    try {
                        point(predicted,0,-1,sheet.transform,real)?.takeIf {
                            it.timestampMs > real.timestampMs && (it.pos-real.pos).length()*scale < 80*density
                        }
                    } finally { predicted.recycle() }
                }
            } catch (_: IllegalArgumentException) { predictor = null; null }
              catch (_: IllegalStateException) { predictor = null; null }
        }
        showPreview(sheet,input.preview(forecast))
    }

    private fun paintPreview(sheet: Sheet,preview: Preview,ink: Boolean) {
        val packet = Segment(display.gestureId,sheet.transform,sheet.width,sheet.height,
            preview,display.frame.darkInk(sheet),sheet.infinite,sheet.images,density,display.frame.dimClip(sheet))
        if (ink) display.front(packet)
        else overlay.show(checkNotNull(sheet.pane),packet)
        if (preview is Preview.Trace && preview.eraserTip != null) cursor.invalidate()
    }

    private fun showPreview(sheet: Sheet,preview: Preview) {
        val ink = preview is Preview.Trace && gesture?.tool == Tool.INK
        paintPreview(sheet,preview,ink)
        if (zoom != null && sheet.pane != null) peer?.mirror(sheet.pane,preview,ink)
    }

    private fun endScaling(restore: Boolean = true) {
        if (!scaling) return
        scaling = false
        if (restore) {
            redraw()
            if (!lower && zoom != null) peer?.redraw()
        }
    }

    private fun moveViewport(pivot: Vec2,delta: Vec2,factor: Float): Boolean {
        val (page,view) = if (model.infinite) anchor to InfiniteCanvas.navigate(tr,pivot,delta,factor)
            else layoutForBook().navigate(anchor,tr,pivot,delta,factor)
        if (page==anchor && view==tr) return false
        val vertical = page!=anchor || view.offset.y!=tr.offset.y
        tr = view
        if (page!=anchor) {
            anchor = page
            // The model coalesces scroll focus behind the writer and delays
            // persisting the last page by 250 ms, including during a fling.
            model.focus(page,reset)
        }
        if (vertical && canScrub()) scroller.show()
        redraw()
        return true
    }

    private fun navigate(e: MotionEvent,indices: List<Int>,apply: Boolean) {
        if (lower) return
        if (indices.isEmpty()) { lastCenter = null; return }
        val positions = indices.map { Vec2(e.getX(it),e.getY(it)) }
        val center = positions.reduce(Vec2::plus)*(1f/positions.size)
        val span = if (positions.size >= 2) (positions[1]-positions[0]).length() else 0f
        val previous = lastCenter
        if (apply && previous != null && taps.moved) {
            val delta = center-previous
            val factor = if (distance > slop && span > slop) span/distance else 1f
            if (factor != 1f) scaling = true
            if (abs(factor-1f) > .015f) pinched = true
            panX += delta.x
            moveViewport(previous,delta,factor)
        }
        lastCenter = center
        distance = span
    }

    private fun endNavigation(velocity: Vec2?) {
        if (lower || pinched || !taps.moved) return
        if (!model.infinite && !model.continuous && tr.scale<=layoutForBook().fitScale*1.05f) {
            if (abs(panX)>max(72*density,width*.18f)) model.jump(anchor+if (panX<0) 1 else -1)
            return
        }
        if (velocity==null) return
        val expected = reset
        val center = Vec2(width*.5f,height*.5f)
        motion.fling(velocity) { delta ->
            surfaceReady && display.ready && !model.busy && model.desk?.locked!=true &&
                reset==expected && model.reset==expected && anchor in model.pages.indices &&
                moveViewport(center,delta,1f)
        }
    }

    private fun fingerClick(e: MotionEvent) {
        val previous = fingerTap
        fingerTap = null
        val screen = Vec2(e.x,e.y)
        val sheet = hitSheet(screen) ?: return
        val world = sheet.transform.world(screen)
        if (tap(sheet,world,e.eventTime)) return
        val pane = sheet.pane ?: return
        val state = model.rich ?: return
        if (lower || e.getToolType(0)!=TOOL_TYPE_FINGER || !pane.tools.stylusOnly ||
            pane.tools.tool!=Tool.INK || pane.selected.isNotEmpty() || state.draft!=null ||
            state.placingText || state.capturing || state.crop!=null || !surfaceReady || !display.ready) return
        val reach = 5f*density/sheet.transform.scale
        val excerptHit = if (model.settings.showExcerptFrames) sheet.excerptAt(world) else null
        val near = if (excerptHit == null) pane.visible(Bounds(world.x,world.y,world.x,world.y).expand(reach)) else emptyList()
        for (item in near) when (item) {
            is BoxElement -> if (item.hit(world,reach)) return
            is StrokeElement -> {
                // Test the ink, not its entire bounding box. The first sample also
                // covers a single-point stroke with no segments.
                var a = item.points.first()
                for (b in item.points) {
                    val radius = max(Brush.width(item,a),Brush.width(item,b))*.5f
                    if (world.distanceToLine(a.pos,b.pos)<=reach+radius) return
                    a = b
                }
            }
        }
        if (previous==null || previous.page!=pane.pageId ||
            e.eventTime-previous.time !in 1L..ViewConfiguration.getDoubleTapTimeout().toLong() ||
            (screen-previous.point).length()>doubleSlop) {
            if (excerptHit != null) {
                state.excerptBar = ExcerptBar(excerptHit,Bounds.of(
                    sheet.pdfRect.excerptArea(excerptHit.rect()).corners.map(sheet.transform::screen)),screen.y)
            }
            // Keep the first tap for the normal double-tap zoom recognizer.
            fingerTap = Tap(pane.pageId,screen,e.eventTime)
            return
        }
        if (!focusSheet(sheet,pane)) return
        val layout = layoutForBook()
        val fit = if (model.infinite) InfiniteCanvas.home(layout.window) else layout.fit(anchor)
        val factor = 2.2f*fit.scale/tr.scale
        animateTo(when {
            tr.scale>fit.scale*1.15f -> fit
            model.infinite -> InfiniteCanvas.navigate(tr,screen,Vec2(0f,0f),factor)
            else -> layout.centered(anchor,tr.zoom(factor,screen))
        })
    }

    override fun performClick(): Boolean { super.performClick(); return true }

    internal val penDown get() = guard.penId != null
    private fun blocksPeer(now: Long) = gesture != null || guard.penId != null || guard.hoverActive ||
        guard.lastStylusTimeMs?.let { now-it < 350L } == true

    private fun dragTarget(e: MotionEvent,i: Int,up: Boolean): Boolean {
        val target = zoom ?: return false
        if (lower || !target.moving) return false
        target.drag(Vec2(e.getX(i),e.getY(i)))
        if (up) target.release()
        cursor.invalidate()
        peer?.syncDock()
        return true
    }

    private fun cancelTarget() {
        if (lower || zoom?.moving != true) return
        zoom?.release(cancel=true)
        cursor.invalidate()
        peer?.syncDock()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val action = e.actionMasked
        val i = e.actionIndex
        val down = action == ACTION_DOWN || action == ACTION_POINTER_DOWN
        if (down) {
            if (::model.isInitialized) model.rich?.excerptBar = null
            brakedFling = action == ACTION_DOWN && e.getToolType(i) == TOOL_TYPE_FINGER && motion.flinging
            if (brakedFling) {
                fingerTap = null
                textTap = null
            }
            motion.stop()
            if (::lifecycle.isInitialized) peer?.stopMotion()
            if (isPen(e,i)) {
                stopMotion()
                clearHover()
            } else if (action==ACTION_DOWN && scroller.dragging) scroller.hide()
        }
        if (action == ACTION_DOWN) {
            if (::model.isInitialized && reset != model.reset) syncViewport()
            if (overlay.waiting) overlay.clear()
            abort()
            if (guard.penId != null) guard.cancel(e.eventTime)
            parent?.requestDisallowInterceptTouchEvent(true)
            taps.reset(e.eventTime)
            pinched = false
            panX = 0f
            lastCenter = null
        }
        if (!::model.isInitialized || action == ACTION_CANCEL || model.busy || model.desk?.locked == true ||
            reset != model.reset || model.pages.isEmpty()) {
            stopMotion()
            if (::model.isInitialized) cancelTarget()
            overlay.clear()
            guard.cancel(e.eventTime)
            abort()
            return true
        }

        // Never construct a page point (or a rotation vector) from invalid input.
        // A bad sample can end real ink, but must not commit a partial transform.
        if ((0 until e.pointerCount).any { !e.getX(it).isFinite() || !e.getY(it).isFinite() }) {
            stopMotion()
            cancelTarget()
            guard.cancel(e.eventTime)
            if (gesture?.tool == Tool.INK) finish(inkOnly=true) else abort()
            return true
        }
        val up = action == ACTION_UP || action == ACTION_POINTER_UP
        val cancelled = e.flags and FLAG_CANCELED != 0
        if (down && !cancelled && isPen(e,i)) {
            model.desk?.focus(model)
            // A new pen may take over a suppressed palm stream or a provisional finger stroke.
            abort()
            cancelTarget()
            peer?.let { other ->
                other.releaseHover(e.eventTime)
                if (other.guard.penId != null) other.finishForStop()
                else {
                    other.abort()
                    other.cancelTarget()
                }
            }
            guard.penDown(e.getPointerId(i),e.eventTime)
            if (takeZoom(Vec2(e.getX(i),e.getY(i)),true)) return true
            start(e,i)
            return true
        }
        guard.penId?.let { id ->
            val idx = e.findPointerIndex(id)
            when (guard.penEvent(e.eventTime,idx,i,up,cancelled)) {
                PalmGuard.PenAction.CANCEL -> { cancelTarget(); abort() }
                PalmGuard.PenAction.FINISH -> if (!dragTarget(e,idx,true)) sample(e,idx,true)
                PalmGuard.PenAction.SAMPLE -> if (!dragTarget(e,idx,false)) sample(e,idx,false)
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
        if (!guard.allowTouch(action == ACTION_DOWN,e.eventTime,major,cancelled || peer?.blocksPeer(e.eventTime)==true ||
                model.desk?.visible?.any { it !== model && it.life.writing } == true)) {
            stopMotion()
            cancelTarget()
            abort()
            lastCenter = null
            return true
        }
        if (scroller.dragging) {
            if (!canScrub() || e.pointerCount!=1 || e.getToolType(0)!=TOOL_TYPE_FINGER) {
                stopMotion()
                return true
            }
            val target = scroller.drag(e.y)
            if (action==ACTION_UP) {
                scroller.hide()
                lifecycle.finishInput()
                model.jump(target)
            }
            return true
        }
        if (down) {
            model.desk?.focus(model)
            taps.down(e.getPointerId(i),Vec2(e.getX(i),e.getY(i)),e.pointerCount)
            if (taps.maximum > 1) {
                stopMotion()
                cancelTarget()
                abort()
            } else if (takeZoom(Vec2(e.x,e.y),false)) {
                stopMotion()
                return true
            } else if (e.getToolType(i)==TOOL_TYPE_FINGER && canScrub() &&
                scroller.take(Vec2(e.x,e.y),anchor,model.pages.size,zoom?.target)) {
                fingerTap = null
                return true
            } else if (model.rich?.capturing == true || model.active?.tools?.stylusOnly == false || model.active?.let {
                    it.tools.tool == Tool.LASSO && it.selected.isNotEmpty()
                } == true) {
                stopMotion()
                start(e,i)
            }
        }
        if (dragTarget(e,0,up)) return true
        if (!taps.moved) for (j in indices) {
            val id = e.getPointerId(j)
            for (h in 0 until e.historySize) {
                val x = e.getHistoricalX(j,h)
                val y = e.getHistoricalY(j,h)
                if (x.isFinite() && y.isFinite()) taps.track(id,Vec2(x,y))
            }
            taps.track(id,Vec2(e.getX(j),e.getY(j)))
        }
        if (gesture != null || captureStart != null) {
            if (!down) sample(e,0,up)
        } else if (taps.maximum > 1 || model.active?.tools?.stylusOnly != false) {
            val finger = !lower && surfaceReady && display.ready && taps.maximum==1 && e.getToolType(0)==TOOL_TYPE_FINGER
            if (finger && (action==ACTION_DOWN || action==ACTION_MOVE)) motion.track(e)
            navigate(e,indices.filterNot { up && it == i },action == ACTION_MOVE)
            if (action == ACTION_UP) {
                val velocity = motion.release(e)
                val count = taps.tapCount(e.eventTime)
                if (count!=1) fingerTap = null
                when (count) {
                    1 -> if (!brakedFling) {
                        fingerClick(e)
                        performClick()
                    }
                    2 -> if (model.settings.tapHistory) model.edit { undo() }
                    3 -> if (model.settings.tapHistory) model.edit { redo() }
                    0 -> endNavigation(velocity.takeIf { finger })
                }
                endScaling()
            }
        }
        return true
    }
}
