package com.inkslate.notes

import androidx.activity.ComponentActivity
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.os.Looper
import android.view.*
import android.view.MotionEvent.*
import androidx.core.view.children
import androidx.graphics.surface.SurfaceControlCompat
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject

/** Pixel comparisons require the allocating branch, not the plain-colour low-memory
 * fallback exercised by ResizeVeilTest. A shared Robolectric worker can still have
 * garbage from earlier test classes. Collect only close to the real guard, before
 * the single cover call. Never bypass the guard or retry a failed snapshot. */
internal fun snapshotTestHeadroom(w: Int, h: Int): Long {
    val runtime = Runtime.getRuntime()
    fun available() = runtime.maxMemory() - runtime.totalMemory() + runtime.freeMemory()
    val reserve = 12L*w*h
    val before = available()
    if (before >= 2*reserve) return before
    runtime.gc()
    val after = available()
    println("SNAPSHOT_HEAP size=${w}x$h before=$before after=$after reserve=$reserve")
    check(after >= reserve) { "Not enough snapshot test headroom: $after < $reserve" }
    return after
}

/** Only replace the platform compositor. AndroidX and InkRenderer still latch and consume tickets. */
@Implements(SurfaceControl.Transaction::class)
class TestInkTransaction {
    @RealObject private lateinit var transaction: SurfaceControl.Transaction
    private val listeners = mutableListOf<Runnable>()

    @Implementation fun addTransactionCommittedListener(
        executor: Executor, listener: SurfaceControl.TransactionCommittedListener
    ): SurfaceControl.Transaction {
        listeners.add(Runnable { executor.execute { listener.onTransactionCommitted() } })
        return transaction
    }

    @Implementation fun apply() {
        listeners.forEach { it.run() }
        listeners.clear()
    }
}

/** Real InkView, events and Android lifecycle, with a controllable replacement for the GPU. */
internal class InkViewHarness(model: NotebookModel, start: Boolean = true, dock: Boolean = false,
                              val lifecycle: EditorLifecycle = EditorLifecycle(),
                              nativeWindow: Boolean = false, frames: MotionFrames? = null) : AutoCloseable {
    private val screen = Robolectric.buildActivity(ComponentActivity::class.java).setup()
    private val texture = SurfaceTexture(0)
    // Native graphics has no SurfaceTexture consumer. An ImageReader supplies a
    // valid native Surface without replacing the window or graphics runtime.
    private val reader = if (nativeWindow)
        android.media.ImageReader.newInstance(64,64,android.graphics.PixelFormat.RGBA_8888,2) else null
    private var target = reader?.surface ?: Surface(texture)
    private val surface = object : SurfaceView(screen.get()) {
        private val delegate = super.getHolder()
        private val forwarding = object : SurfaceHolder by delegate {
            override fun getSurface() = target
        }
        override fun getHolder(): SurfaceHolder = forwarding
    }
    val history = mutableListOf<Buffers>()
    val current get() = history.last()
    val view = InkView(screen.get(), surface, frames) { child, painter ->
        Buffers(painter, child.width, child.height) {
            (child.parent as InkView).veil.visibility == View.VISIBLE
        }.also(history::add)
    }
    init {
        view.bind(model, lifecycle,dock)
        screen.get().setContentView(view)
        if (start) {
            advance()
            resize(800, 1080)
        }
    }

    class Buffers(val painter: InkRenderer, val width: Int, val height: Int, val covered: () -> Boolean) : InkBuffers {
        val tickets = mutableListOf<Long>()
        val commits = mutableListOf<Boolean>()
        val previews = mutableListOf<Segment>()
        val frames = mutableListOf<Frame>()
        var released = false
        var inkAtRelease: Int? = null
        var coveredAtRelease = false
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
        var cancels = 0
        override fun cancel() { check(!released); cancels++ }
        var deferredRelease = false
        var completion: (() -> Unit)? = null
        override fun release(done: () -> Unit) {
            check(!released)
            coveredAtRelease = covered()
            inkAtRelease = painter.frame.sheets.firstOrNull()?.pane?.scene?.elements?.size
            released = true
            if (deferredRelease) completion = done else done()
        }
        fun present() = painter.presented(tickets.last())

        fun record() = painter.onDrawMultiBufferedLayer(Canvas(), width, height, emptyList())

        fun presentRecorded() {
            val control = SurfaceControlCompat.Builder().setName("test ink").build()
            try {
                SurfaceControlCompat.Transaction().use { transaction ->
                    painter.onMultiBufferedLayerRenderComplete(control, control, transaction)
                    transaction.commit()
                }
            } finally { control.release() }
        }
    }

    fun advance(ms: Long = 40L) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)

    fun background() { screen.pause().stop() }
    fun foreground() { screen.restart().start().resume().visible() }
    fun destroySurface() {
        shadowOf(surface).fakeSurfaceHolder.callbacks.toList().forEach { it.surfaceDestroyed(surface.holder) }
    }

    fun resize(width: Int, height: Int, waitMs: Long = 140L) {
        fun exact(value: Int) = View.MeasureSpec.makeMeasureSpec(value, View.MeasureSpec.EXACTLY)
        view.measure(exact(width), exact(height))
        view.layout(0, 0, width, height)
        surfaceChanged(width, height, waitMs=waitMs)
    }

    fun surfaceChanged(width: Int, height: Int, valid: Boolean = true, waitMs: Long = 140L) {
        if (!valid) target.release() else if (!target.isValid) target = Surface(texture)
        if (width > 0 && height > 0) surface.layout(0, 0, width, height)
        shadowOf(surface).fakeSurfaceHolder.callbacks.toList().forEach {
            it.surfaceChanged(surface.holder, 1, width, height)
        }
        advance(waitMs)
    }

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
        reader?.close()
        texture.release()
    }
}

internal fun InkView.sendPointer(time: Long, action: Int, pen: Boolean, vararg xy: Pair<Float, Float>,
                                 flags: Int = 0,major: Float = 24f,buttons: Int = 0,eraser: Boolean = false) {
    val props = Array(xy.size) { i -> PointerProperties().apply {
        id = i
        toolType = if (eraser) TOOL_TYPE_ERASER else if (pen) TOOL_TYPE_STYLUS else TOOL_TYPE_FINGER
    } }
    val coords = Array(xy.size) { i -> PointerCoords().apply {
        x = xy[i].first
        y = xy[i].second
        pressure = .55f
        touchMajor = major
    } }
    val event = MotionEvent.obtain(time / 100 * 100, time, action, xy.size, props, coords,
        0, buttons, 1f, 1f, 1, 0, if (pen) InputDevice.SOURCE_STYLUS else InputDevice.SOURCE_TOUCHSCREEN, flags)
    try {
        when (action) {
            ACTION_HOVER_ENTER, ACTION_HOVER_MOVE, ACTION_HOVER_EXIT -> onHoverEvent(event)
            ACTION_BUTTON_PRESS, ACTION_BUTTON_RELEASE -> {
                // The framework sets actionButton separately from the remaining held buttons.
                MotionEvent::class.java.getMethod("setActionButton",Integer.TYPE).invoke(event,BUTTON_STYLUS_PRIMARY)
                onGenericMotionEvent(event)
            }
            else -> onTouchEvent(event)
        }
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
