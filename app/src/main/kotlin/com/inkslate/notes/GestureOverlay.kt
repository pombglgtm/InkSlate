package com.inkslate.notes

import android.content.Context
import android.graphics.Canvas
import android.graphics.Path
import android.view.View
import com.inkslate.canvas.DocumentPaneSession
import com.inkslate.canvas.Vec2
import kotlin.math.ceil
import kotlin.math.floor

/** A normal window-buffered View above the SurfaceView. Only the UI thread touches its state. */
@android.annotation.SuppressLint("ViewConstructor")
internal class GestureOverlay(
    context: Context,
    private val recorded: (editing: Boolean) -> Unit,
    private val failed: () -> Unit
) : View(context) {
    private val painter = PagePainter()
    private val selection = SelectionGeometry()
    private val trail = Path()
    private var consumed = 0
    private var packet: Segment? = null
    private var pane: DocumentPaneSession? = null
    private var firstFrame: Runnable? = null
    private var hidden = false
    private var after: Long? = null
    private var stillCurrent: (() -> Boolean)? = null
    private val expire = Runnable { clear() }
    val preview get() = packet?.preview
    val moving get() = preview is Preview.Object || preview is Preview.Drag || preview is Preview.Rotate ||
        preview is Preview.Strip
    val movingNow get() = moving && !waiting
    val waiting get() = after != null
    fun hides(target: DocumentPaneSession?) = hidden && pane === target

    fun show(target: DocumentPaneSession, next: Segment) {
        if (waiting || pane !== target) clear()
        if (packet == null) selection.begin(next.gesture)
        pane = target
        when (val guide = next.preview) {
            is Preview.Trace -> {
                for (p in guide.batch.after(consumed)) {
                    if (consumed == 0) {
                        trail.moveTo(p.x,p.y)
                        consumed = guide.batch.sequence
                    }
                    trail.lineTo(p.x,p.y)
                }
                consumed = guide.batch.sequence
            }
            is Preview.Drag -> {
                val dirty = selection.plan(next)?.dirty ?: return
                val start = next.transform.screen(Vec2(dirty.l,dirty.t))
                val end = next.transform.screen(Vec2(dirty.r,dirty.b))
                packet = next
                @Suppress("DEPRECATION")
                invalidate(floor(start.x).toInt(),floor(start.y).toInt(),ceil(end.x).toInt(),ceil(end.y).toInt())
                return
            }
            is Preview.Object, is Preview.Rotate, is Preview.Strip -> Unit
        }
        packet = next
        invalidate()
    }

    fun updateColors(frame: Frame) {
        val current = packet ?: return
        val sheet = frame.sheets.firstOrNull { it.pane === pane } ?: return
        val dark = frame.darkInk(sheet)
        val clip = frame.dimClip(sheet)
        if (current.dark == dark && current.dimClip == clip) return
        packet = current.copy(dark=dark,dimClip=clip)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val current = packet ?: return
        guardRender({
            post { if (packet === current) failed() }
            return
        }) { painter.drawPreview(canvas,width,height,current,trail) }
        // The window must record its first pose before the original (or the live pen
        // prediction during shape recognition) can be removed from the surface.
        if (firstFrame != null || waiting || !moving) return
        val edit = current.preview is Preview.Drag || current.preview is Preview.Rotate ||
            (current.preview as? Preview.Object)?.editing == true
        val task = object : Runnable {
            override fun run() {
                if (firstFrame !== this || waiting) return
                hidden = edit
                recorded(edit)
            }
        }
        firstFrame = task
        postOnAnimation(task)
    }

    fun handoff(lastSubmission: Long) {
        if (!moving) return clear()
        firstFrame?.let { removeCallbacks(it) }
        firstFrame = null
        hidden = false
        val target = checkNotNull(pane)
        val tools = target.tools
        val selection = target.selected
        val scene = target.scene
        stillCurrent = { target.tools == tools && target.selected === selection && target.scene === scene }
        // The previous scene (possibly hiding the original) can still be in flight.
        after = lastSubmission
        postDelayed(expire,1000L)
    }

    fun presented(id: Long) {
        if (id > (after ?: return)) clear()
    }

    fun checkHandoff(crop: CropMode?) {
        if (waiting && (stillCurrent?.invoke() != true || (preview as? Preview.Object)?.crop != crop)) clear()
    }

    fun clear() {
        if (packet == null) return
        firstFrame?.let { removeCallbacks(it) }
        firstFrame = null
        removeCallbacks(expire)
        hidden = false
        after = null
        stillCurrent = null
        if (preview is Preview.Rotate) painter.clearPaths()
        packet = null
        pane = null
        consumed = 0
        trail.rewind()
        selection.end()
        invalidate()
    }

    override fun onDetachedFromWindow() {
        clear()
        super.onDetachedFromWindow()
    }
}
