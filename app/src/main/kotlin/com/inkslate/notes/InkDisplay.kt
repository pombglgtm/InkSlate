package com.inkslate.notes

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceView
import android.view.View
import androidx.graphics.lowlatency.CanvasFrontBufferedRenderer
import java.util.concurrent.atomic.AtomicBoolean

/** The device adapter is the only boundary replaced in the deterministic view tests. */
internal interface InkBuffers {
    fun front(segment: Segment)
    fun scene(commit: Boolean)
    fun cancel()
    fun release(done: () -> Unit)
}

internal class HardwareInkBuffers(surface: SurfaceView, painter: InkRenderer) : InkBuffers {
    private val renderer = CanvasFrontBufferedRenderer(surface, painter)
    override fun front(segment: Segment) = renderer.renderFrontBufferedLayer(segment)
    override fun scene(commit: Boolean) {
        if (commit) renderer.commit() else renderer.renderMultiBufferedLayer(emptyList())
    }
    override fun cancel() = renderer.cancel()
    override fun release(done: () -> Unit) = renderer.release(true,done)
}

/** Confined to the view thread. Drawing never waits for UI, storage, or the PDF renderer. */
internal class InkDisplay(
    private val view: View,
    private val create: (InkRenderer) -> InkBuffers,
    private val onPresented: (Long) -> Unit,
    private val report: (paused: Boolean) -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private val recovery = RenderRecovery()
    private val frames = FrameInvalidation()
    private var painter: InkRenderer? = null
    private var buffers: InkBuffers? = null
    private var requested = false
    private var retiring: InkBuffers? = null
    private val releaseTimeout = Runnable {
        // Do not allocate in a loop if the driver has stopped acknowledging releases.
        retiring = null
        if (requested) {
            requested = false
            report(true)
        }
    }
    private var posted = false
    private var drawing = false
    private var latest: Segment? = null
    var gestureId = 0L
        private set
    var frame = Frame(emptyList(), false, -1)
        private set
    val ready get() = buffers != null
    var lastSubmission = 0L
        private set

    private val tick = Runnable {
        posted = false
        submit()
    }
    private val timeout = Runnable { recover(recovery.generation, "timeout", null) }

    fun start() {
        if (requested) return
        requested = true
        recovery.restart()
        createBuffers()
    }

    private fun createBuffers() {
        if (!requested || ready || retiring != null) return
        val generation = recovery.generation
        val notified = AtomicBoolean()
        fun fail(where: String, cause: Throwable) {
            if (notified.compareAndSet(false, true)) main.post { recover(generation, where, cause) }
        }
        val renderer = InkRenderer(
            presented = { id -> main.post {
                if (generation == recovery.generation && frames.presented(id)) {
                    main.removeCallbacks(timeout)
                    onPresented(id)
                    // AndroidX hides the front layer when the scene transaction commits.
                    // A new stroke may have started while that transaction was in flight.
                    if (drawing) replay() else schedule()
                }
            } },
            failed = ::fail
        )
        renderer.frame = frame
        painter = renderer
        guardRender({ fail("create", it) }) {
            buffers = create(renderer)
            frames.replaceSurface()
            if (drawing) replay() else schedule()
        }
    }

    fun stop() {
        requested = false
        recovery.restart()
        releaseBuffers()
        drawing = false
        latest = null
    }

    private fun releaseBuffers() {
        main.removeCallbacks(timeout)
        view.removeCallbacks(tick)
        posted = false
        frames.replaceSurface()
        painter?.front?.end()
        val old = buffers
        buffers = null
        painter = null
        if (old == null) return
        retiring = old
        main.postDelayed(releaseTimeout,3000)
        // AndroidX detaches its holder callback synchronously, then frees native buffers
        // on its renderer thread. Only the latest start request may outlive that fence.
        fun released() {
            main.post {
                if (retiring === old) {
                    main.removeCallbacks(releaseTimeout)
                    retiring = null
                    createBuffers()
                }
            }
        }
        guardRender({ Log.w("InkSlateCanvas", "release ${it.javaClass.simpleName}"); released() }) {
            old.release(::released)
        }
    }

    private fun recover(generation: Long, where: String, cause: Throwable?) {
        val action = recovery.fail(generation, SystemClock.uptimeMillis())
        if (action == Recovery.IGNORE) return
        // Never log a document, URI, exception message, stroke, page or screen coordinates.
        Log.w("InkSlateCanvas", "$where ${cause?.javaClass?.simpleName.orEmpty()} $action")
        requested = action == Recovery.REBUILD
        releaseBuffers()
        report(action == Recovery.PAUSE)
        if (action == Recovery.REBUILD) createBuffers()
    }

    private inline fun send(where: String, block: (InkBuffers) -> Unit) {
        val target = buffers ?: return
        val generation = recovery.generation
        guardRender({ main.post { recover(generation, where, it) } }) { block(target) }
    }

    fun needsScene(revision: Int, dark: Boolean) = frames.request(revision, dark, drawing)

    fun update(scene: Frame, commit: Boolean = false) {
        frame = scene
        painter?.frame = scene
        frames.invalidate(commit)
        if (commit && frames.ready && !drawing) submit() else schedule()
    }

    fun invalidate() {
        frames.invalidate()
        schedule()
    }

    private fun schedule() {
        if (!ready || drawing || posted || !frames.ready) return
        posted = true
        view.postOnAnimation(tick)
    }

    private fun submit() {
        if (drawing || !ready) return
        val ticket = frames.begin(frame.revision, frame.dark) ?: return
        lastSubmission = ticket.id
        painter?.submission = ticket.id
        main.postDelayed(timeout, 3000)
        send("submit") { it.scene(ticket.commit) }
    }

    fun begin() {
        drawing = true
        painter?.front?.begin(++gestureId)
    }

    fun front(segment: Segment) {
        require(segment.preview is Preview.Trace)
        latest = segment
        send("preview") { it.front(segment) }
    }

    private fun replay() {
        begin()
        latest?.let { front(it.copy(gesture = gestureId)) }
    }

    fun end(cancel: Boolean) {
        if (!drawing) return
        painter?.front?.end()
        drawing = false
        latest = null
        if (cancel) {
            send("cancel") { it.cancel() }
            schedule()
        }
    }
}
