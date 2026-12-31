package com.inkslate.notes

import android.graphics.Canvas
import android.graphics.Paint
import androidx.compose.runtime.*
import com.inkslate.canvas.*
import kotlin.math.*

/** One document, two cameras. Only the upper window writes the pane's saved viewport. */
internal class ZoomSession {
    var enabled by mutableStateOf(false)
        private set
    var factor by mutableFloatStateOf(3f)
        private set
    var box: ZoomBox? = null
        private set
    var pageId: String? = null
        private set
    private var main = ViewportTransform()
    private var paper: Vec2? = null
    private var window = Vec2(1f,1f)
    private var dock = Vec2(0f,0f)
    private var follow = false
    private var resizing = false
    private var grab: Vec2? = null
    private var start: ZoomBox? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    val target get() = if (enabled && dock.x>0f && dock.y>0f) box?.target(main,dock) else null
    val moving get() = grab != null

    fun toggle() {
        if (enabled) close() else enabled = true
    }

    fun close() {
        enabled = false
        reset()
    }

    /** A page turn keeps the dock open but drops the old page's target. */
    fun reset() {
        box = null
        pageId = null
        follow = false
        grab = null
        start = null
    }

    private fun constrained(value: ZoomBox) = paper?.let { value.constrain(it,main,dock) } ?: value

    /** Physical pan required when an explicit step reaches an edge. */
    fun align(page: String,view: ViewportTransform,size: Vec2,pageSize: Vec2?): Vec2 {
        val newPage = pageId != page || box == null
        main = view
        window = size
        paper = pageSize
        pageId = page
        if (newPage) box = ZoomBox(main.world(window*.5f),factor)
        box = constrained(checkNotNull(box))
        val delta = visibility()
        if (follow) {
            follow = false
            return delta
        }
        if (delta.x != 0f || delta.y != 0f) box = constrained(checkNotNull(box).moveBy(delta,main))
        return Vec2(0f,0f)
    }

    fun transform(size: Vec2): ViewportTransform? {
        dock = size
        val previous = box ?: return null
        box = constrained(previous)
        return box?.transform(main,dock)
    }

    fun step(direction: Int) {
        require(direction in -1..1)
        val current = box ?: return
        box = constrained(current.step(direction,main,dock))
        follow = true
    }

    fun resize(value: Float) {
        factor = value.coerceIn(2.5f,4f)
        box = box?.let { constrained(it.resized(factor)) }
    }

    private fun visibility(): Vec2 {
        val bounds = target ?: return Vec2(0f,0f)
        fun shift(left: Float,right: Float,extent: Float): Float {
            val margin = min(12f,max(0f,(extent-(right-left))/2))
            return when {
                right-left > extent -> (extent-left-right)/2
                left < margin -> margin-left
                right > extent-margin -> extent-margin-right
                else -> 0f
            }
        }
        return Vec2(shift(bounds.l,bounds.r,window.x),shift(bounds.t,bounds.b,window.y))
    }

    fun take(point: Vec2,radius: Float,stylus: Boolean): Boolean {
        val b = target ?: return false
        resizing = (b.corners[2]-point).length() <= radius
        val centerGrip = (Vec2(b.center.x,b.t)-point).length() <= radius
        if (!resizing && !centerGrip && (stylus || point !in b)) return false
        grab = point
        start = box
        return true
    }

    fun drag(point: Vec2) {
        val origin = grab ?: return
        val original = start ?: return
        val delta = point-origin
        if (resizing) {
            val d = dock*(.5f/original.factor)
            val proportion = max(.1f,1f+delta.dot(d)/max(1f,d.dot(d)))
            resize(original.factor/proportion)
        } else box = constrained(original.moveBy(delta,main))
        val shift = visibility()
        if (shift.length() > 0f) box = constrained(checkNotNull(box).moveBy(shift,main))
    }

    fun release(cancel: Boolean = false) {
        if (cancel && moving) start?.let { box=it; factor=it.factor }
        start = null
        grab = null
    }

    fun draw(canvas: Canvas,density: Float) {
        val b = target ?: return
        paint.style = Paint.Style.FILL
        paint.color = 0x163689ef
        canvas.drawRect(b.l,b.t,b.r,b.b,paint)
        paint.color = 0xff2175de.toInt()
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = density*2
        canvas.drawRect(b.l,b.t,b.r,b.b,paint)
        paint.style = Paint.Style.FILL
        val grip = min(25*density,b.width*.25f)
        canvas.drawRoundRect(b.center.x-grip,b.t-4*density,b.center.x+grip,b.t+4*density,
            4*density,4*density,paint)
        canvas.drawCircle(b.r,b.b,9*density,paint)
        paint.color = 0xffffffff.toInt()
        canvas.drawCircle(b.r,b.b,4*density,paint)
    }
}

internal fun NotebookModel.toggleZoom() {
    if (busy) return
    rich?.capturing = false
    rich?.zoom?.toggle()
    document?.updateWindows()
    refresh()
}

internal fun NotebookModel.stepZoom(direction: Int) {
    if (busy) return
    rich?.zoom?.step(direction)
    refresh()
}
