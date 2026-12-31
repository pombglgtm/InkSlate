package com.inkslate.notes

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View
import com.inkslate.canvas.Bounds
import com.inkslate.canvas.Vec2
import kotlin.math.min
import kotlin.math.roundToInt

/** Painted in the cursor layer, with no independent touch target over the canvas.
 * Only InkView can start a drag, after pen, palm and editing hit tests. */
internal class FastScroller(private val host: View,private val stacked: () -> Boolean = { false }) {
    private val dp = host.resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 13f*dp
        typeface = Typeface.create("sans-serif-medium",Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    private var fadeAt = 0L
    private val fade = Runnable { host.invalidate() }
    private var grab = 0f
    private var position = 0f
    private var count = 0
    val dragging get() = count>0

    /** Keep clear of the top-end zoom reset, and inside this pane even in split view. */
    // Stacked views put reset at top-start. Keep at least a 44dp touch
    // target while leaving real travel inside a short, wide comparison pane.
    private val compact get() = host.height<164*dp && host.width>=280*dp && stacked()
    private val grip get() = (if (compact) 22f else 31f)*dp
    private val start get() = (if (compact) 25f else 94f)*dp
    private val end get() = host.height-(if (compact) 25f else 42f)*dp
    private val cx get() = host.width-18f*dp
    private val alpha get() = if (dragging) 1f else
        ((fadeAt+200L-SystemClock.uptimeMillis())/200f).coerceIn(0f,1f)

    fun show() {
        fadeAt = SystemClock.uptimeMillis()+1550
        host.removeCallbacks(fade)
        host.postDelayed(fade,1550)
        host.invalidate()
    }

    fun hide() {
        if (fadeAt==0L && !dragging) return
        count = 0
        fadeAt = 0
        host.removeCallbacks(fade)
        host.invalidate()
    }

    private fun center(index: Int,total: Int) =
        start+(end-start)*(if (dragging) position else index.toFloat()/(total-1))

    private fun available(index: Int,total: Int,avoid: Bounds?): Boolean {
        if (total<4 || index !in 0 until total || !dragging && fadeAt==0L ||
            end<=start || (compact && end-start<20*dp) || host.width<96*dp || alpha==0f) return false
        val y = center(index,total)
        // InkView gives the zoom frame's resize grips a 16 dp hit radius.
        return dragging || avoid==null || !avoid.expand(16*dp).intersects(Bounds(cx-26*dp,y-grip,cx+18*dp,y+grip))
    }

    fun take(point: Vec2,index: Int,total: Int,avoid: Bounds?): Boolean {
        if (!available(index,total,avoid)) return false
        val y = center(index,total)
        if (point.x !in (cx-26*dp)..host.width.toFloat() || point.y !in y-grip..y+grip) return false
        grab = point.y-y
        position = index.toFloat()/(total-1)
        count = total
        host.invalidate()
        return true
    }

    fun drag(y: Float): Int {
        check(dragging)
        position = ((y-grab-start)/(end-start)).coerceIn(0f,1f)
        host.invalidate()
        return (position*(count-1)).roundToInt()
    }

    fun draw(canvas: Canvas,index: Int,total: Int,avoid: Bounds?) {
        if (!available(index,total,avoid)) return
        val opacity = alpha
        fun color(rgb: Int,a: Int) {
            paint.color = rgb
            paint.alpha = (opacity*a).roundToInt()
        }
        val y = center(index,total)
        val page = if (dragging) (position*(count-1)).roundToInt() else index
        val label = "${page+1} / $total"
        val right = cx-15*dp
        val space = right-6*dp
        paint.textSize = 13*dp
        paint.textSize *= min(1f,(space-12*dp)/paint.measureText(label))
        val left = right-min(space,paint.measureText(label)+20*dp)
        // The grip can be clear of the zoom rectangle while the wider label
        // crosses it. Move just the label, keeping the touch mapping unchanged.
        val labelY = if (avoid!=null && avoid.expand(9*dp).intersects(Bounds(left,y-15*dp,right,y+15*dp))) {
            val above = avoid.t-28*dp
            val below = avoid.b+28*dp
            when {
                above>=76*dp && (y<=avoid.center.y || below>host.height-22*dp) -> above
                below<=host.height-22*dp -> below
                else -> y
            }
        } else y
        color(if (dragging) 0xff075f70.toInt() else 0xff21384b.toInt(),if (dragging) 250 else 215)
        canvas.drawRoundRect(left,labelY-15*dp,right,labelY+15*dp,15*dp,15*dp,paint)
        val radius = grip-6*dp
        canvas.drawRoundRect(cx-9*dp,y-radius,cx+9*dp,y+radius,9*dp,9*dp,paint)
        color(0xffffffff.toInt(),255)
        canvas.drawText(label,(left+right)*.5f,labelY-(paint.ascent()+paint.descent())*.5f,paint)
        for (i in -1..1) {
            val tick = y+i*5*dp
            canvas.drawRoundRect(cx-4*dp,tick-dp,cx+4*dp,tick+dp,dp,dp,paint)
        }
        if (!dragging && SystemClock.uptimeMillis()>=fadeAt) host.postInvalidateOnAnimation()
    }
}
