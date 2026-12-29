package com.inkslate.notes

import android.app.Activity
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.os.Looper
import android.view.*
import android.view.MotionEvent.*
import androidx.core.view.children
import java.util.concurrent.TimeUnit
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf

/** Real InkView, events and Android lifecycle, with a controllable replacement for the GPU. */
internal class InkViewHarness(model: NotebookModel) : AutoCloseable {
    private val screen = Robolectric.buildActivity(Activity::class.java).setup()
    private val texture = SurfaceTexture(0)
    private val target = Surface(texture)
    private val surface = object : SurfaceView(screen.get()) {
        private val delegate = super.getHolder()
        private val forwarding = object : SurfaceHolder by delegate {
            override fun getSurface() = target
        }
        override fun getHolder(): SurfaceHolder = forwarding
    }
    val history = mutableListOf<Buffers>()
    val current get() = history.last()
    val view = InkView(screen.get(), surface) { _, painter -> Buffers(painter).also(history::add) }
    val lifecycle = EditorLifecycle()

    init {
        view.bind(model, lifecycle)
        screen.get().setContentView(view)
        advance()
        view.layout(0, 0, 800, 1080)
        advance()
    }

    class Buffers(val painter: InkRenderer) : InkBuffers {
        val tickets = mutableListOf<Long>()
        val commits = mutableListOf<Boolean>()
        val previews = mutableListOf<Segment>()
        val frames = mutableListOf<Frame>()
        var released = false
        var fail = false
        override fun front(segment: Segment) {
            check(!released)
            previews.add(segment)
        }
        override fun scene(commit: Boolean) {
            check(!released)
            tickets.add(painter.submission)
            commits.add(commit)
            frames.add(painter.frame)
            if (fail) throw IllegalStateException("synthetic submit error")
        }
        override fun cancel() = Unit
        override fun release() { released = true }
        fun present() = painter.presented(tickets.last())
    }

    fun advance(ms: Long = 40L) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)

    fun recreateSurface() {
        val callbacks = shadowOf(surface).fakeSurfaceHolder.callbacks.toList()
        callbacks.forEach { it.surfaceDestroyed(surface.holder) }
        callbacks.forEach {
            it.surfaceCreated(surface.holder)
            it.surfaceChanged(surface.holder, 1, 800, 1080)
        }
        advance()
    }

    fun event(time: Long, action: Int, pen: Boolean, vararg xy: Pair<Float, Float>) =
        view.sendPointer(time, action, pen, *xy)

    fun stroke(at: Long) {
        event(at, ACTION_DOWN, true, 135f to 155f)
        event(at + 10, ACTION_MOVE, true, 142f to 164f)
        event(at + 20, ACTION_UP, true, 158f to 181f)
    }

    fun pinch(at: Long) {
        event(at, ACTION_DOWN, false, 108f to 188f)
        event(at + 1, ACTION_POINTER_DOWN or (1 shl ACTION_POINTER_INDEX_SHIFT), false,
            108f to 188f, 132f to 188f)
        repeat(60) {
            event(at + 2 + it, ACTION_MOVE, false, (108 - it * 2f) to 188f, (132 + it * 2f) to 188f)
        }
        event(at + 65, ACTION_POINTER_UP or (1 shl ACTION_POINTER_INDEX_SHIFT), false,
            -10f to 188f, 250f to 188f)
        event(at + 66, ACTION_UP, false, -10f to 188f)
    }

    override fun close() {
        screen.pause().stop().destroy()
        target.release()
        texture.release()
    }
}

internal fun InkView.sendPointer(time: Long, action: Int, pen: Boolean, vararg xy: Pair<Float, Float>) {
    val props = Array(xy.size) { i -> PointerProperties().apply {
        id = i
        toolType = if (pen) TOOL_TYPE_STYLUS else TOOL_TYPE_FINGER
    } }
    val coords = Array(xy.size) { i -> PointerCoords().apply {
        x = xy[i].first
        y = xy[i].second
        pressure = .55f
        touchMajor = 24f
    } }
    val event = MotionEvent.obtain(time / 100 * 100, time, action, xy.size, props, coords,
        0, 0, 1f, 1f, 1, 0, if (pen) InputDevice.SOURCE_STYLUS else InputDevice.SOURCE_TOUCHSCREEN, 0)
    try {
        if (action == ACTION_HOVER_ENTER || action == ACTION_HOVER_MOVE || action == ACTION_HOVER_EXIT)
            onHoverEvent(event)
        else onTouchEvent(event)
    } finally { event.recycle() }
}

internal data class Ring(val x: Float, val y: Float, val radius: Float, val color: Int, val style: Paint.Style)

// Record actual InkView overlay draws without entering a Surface or reading private state.
internal fun InkView.rings(): List<Ring> {
    val circles = mutableListOf<Ring>()
    val target = object : Canvas() {
        override fun drawCircle(cx: Float, cy: Float, radius: Float, paint: Paint) {
            circles.add(Ring(cx, cy, radius, paint.color, paint.style))
        }
    }
    children.filter { it !is SurfaceView && it.visibility == View.VISIBLE }.forEach { it.draw(target) }
    return circles
}
