package com.inkslate.notes

import android.content.Context
import android.os.SystemClock
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.widget.OverScroller
import com.inkslate.canvas.Vec2
import kotlin.math.abs
import kotlin.math.roundToInt

/** All callbacks and cancellation belong to one attached InkView. */
internal interface MotionFrames {
    val now: Long
    fun post(frame: Runnable)
    fun remove(frame: Runnable)
}

internal class WindowFrames(private val view: View) : MotionFrames {
    override val now get() = SystemClock.uptimeMillis()
    override fun post(frame: Runnable) = view.postOnAnimation(frame)
    override fun remove(frame: Runnable) { view.removeCallbacks(frame) }
}

/** Only a single non-writing finger owns a tracker. PageLayout, rather than a
 * fixed pixel range, constrains each displacement across mixed-size sheets. */
internal class ViewportMotion(context: Context, private val frames: MotionFrames) {
    private val config = ViewConfiguration.get(context)
    private val scroller = OverScroller(context)
    private var tracker: VelocityTracker? = null
    private var pending: Runnable? = null
    private var lastSample = 0L
    val tracking get() = tracker != null
    val flinging get() = pending != null && !scroller.isFinished

    fun track(event: MotionEvent) {
        if (event.actionMasked==MotionEvent.ACTION_DOWN) {
            stop()
            tracker = VelocityTracker.obtain()
        }
        lastSample = event.eventTime
        tracker?.addMovement(event)
    }

    fun release(event: MotionEvent): Vec2 {
        val velocity = tracker ?: return Vec2(0f,0f)
        return try {
            if (event.eventTime-lastSample !in 0..100L) return Vec2(0f,0f)
            velocity.addMovement(event)
            velocity.computeCurrentVelocity(1000,config.scaledMaximumFlingVelocity.toFloat())
            fun axis(v: Float) = if (v.isFinite() && abs(v)>=config.scaledMinimumFlingVelocity) v else 0f
            Vec2(axis(velocity.xVelocity),axis(velocity.yVelocity))
        } finally {
            tracker = null
            velocity.recycle()
        }
    }

    fun stop() {
        tracker?.recycle()
        tracker = null
        pending?.let(frames::remove)
        pending = null
        scroller.forceFinished(true)
    }

    private fun animate(draw: () -> Boolean) {
        val frame = object : Runnable {
            override fun run() {
                if (pending !== this) return
                val more = draw()
                // A callback may have caused a navigation, detach or replacement.
                if (pending !== this) return
                if (more) frames.post(this) else stop()
            }
        }
        pending = frame
        frames.post(frame)
    }

    fun interpolate(apply: (Float) -> Boolean) {
        stop()
        val start = frames.now
        animate {
            val t = ((frames.now-start)/220f).coerceIn(0f,1f)
            apply(t*t*(3-2*t)) && t<1f
        }
    }

    fun fling(velocity: Vec2, move: (Vec2) -> Boolean) {
        stop()
        if (velocity.x==0f && velocity.y==0f) return
        val bound = Int.MAX_VALUE/2
        scroller.fling(0,0,velocity.x.roundToInt(),velocity.y.roundToInt(),-bound,bound,-bound,bound)
        var x = 0
        var y = 0
        animate {
            if (!scroller.computeScrollOffset()) return@animate false
            val delta = Vec2((scroller.currX-x).toFloat(),(scroller.currY-y).toFloat())
            x = scroller.currX
            y = scroller.currY
            // A sub-pixel frame near the tail is not a collision with an edge.
            (delta.x==0f && delta.y==0f || move(delta)) && !scroller.isFinished
        }
    }
}
