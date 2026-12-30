package com.inkslate.notes

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.view.View
import androidx.core.graphics.createBitmap
import androidx.core.view.isVisible

/** One UI-thread raster, retained at native scale through a whole burst of layout changes. */
internal class ResizeVeil(context: Context) : View(context) {
    private var backgroundInk = 0xffe4eaed.toInt()
    private val paint = Paint()
    private val destination = Rect()
    private var generation = -1L
    private var submission = 0L
    private val expire = Runnable { clear() }
    private var fence: Runnable? = null
    internal var snapshot: Bitmap? = null
        private set

    init { visibility = INVISIBLE }

    fun cover(frame: Frame,w: Int,h: Int,oldGeneration: Long,lastSubmitted: Long,
              allocate: (Int,Int) -> Bitmap = { x,y -> createBitmap(x,y) }) {
        generation = oldGeneration
        submission = lastSubmitted
        extend()
        if (snapshot != null && isVisible) return
        backgroundInk = backgroundFor(frame.dark)
        visibility = VISIBLE
        val runtime = Runtime.getRuntime()
        val headroom = runtime.maxMemory() - runtime.totalMemory() + runtime.freeMemory()
        // Retain room for the other pane, paint paths and a new generation of render buffers.
        val maxPixels = minOf(6_000_000L,runtime.maxMemory()/48,headroom/12)
        if (w <= 0 || h <= 0 || w.toLong()*h > maxPixels || frame.sheets.isEmpty()) return
        guardRender({ snapshot = null }) {
            val image = allocate(w,h)
            // Resolve the old frame synchronously, before retiring its PDF and image windows.
            // Never retain a pane or use a Path/Paint owned by the graphics thread.
            val static = frame.copy(sheets=frame.sheets.map {
                it.copy(selected=null,selectedBox=null,hiddenId=null,crop=null,pose=null,hiddenIds=emptySet())
            })
            InkRenderer().drawScene(Canvas(image),w,h,static)
            snapshot = image
        }
        invalidate()
    }

    fun extend() {
        removeCallbacks(expire)
        postDelayed(expire,900L)
    }

    private fun backgroundFor(dark: Boolean) = if (dark) 0xff10151b.toInt() else 0xffe4eaed.toInt()

    /** A page jump can race the first transaction on the replacement surface. Keep the
     * opaque cover but discard the prior page and require a later submission to reveal it. */
    fun discardContent(dark: Boolean,lastSubmitted: Long) {
        snapshot = null
        backgroundInk = backgroundFor(dark)
        submission = lastSubmitted
        invalidate()
    }

    /** Hardware release follows the first covered window frame. Cancelling also drains the fence. */
    fun afterWindowFrame(release: () -> Unit) {
        drainFence()
        if (!isHardwareAccelerated || !isVisible || !isAttachedToWindow) return release()
        val task = object : Runnable {
            override fun run() {
                if (fence !== this) return
                fence = null
                release()
            }
        }
        fence = task
        viewTreeObserver.registerFrameCommitCallback(task)
        invalidate()
    }

    fun presented(current: Long,id: Long) {
        if (current > generation && id > submission) clear()
    }

    private fun drainFence() {
        fence?.let {
            if (viewTreeObserver.isAlive) viewTreeObserver.unregisterFrameCommitCallback(it)
            it.run()
        }
    }

    fun clear() {
        removeCallbacks(expire)
        drainFence()
        visibility = INVISIBLE
        snapshot = null
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(backgroundInk)
        snapshot?.let {
            val x = (width-it.width)/2
            val y = (height-it.height)/2
            destination.set(x,y,x+it.width,y+it.height)
            canvas.drawBitmap(it,null,destination,paint)
        }
    }

    override fun onDetachedFromWindow() {
        clear()
        super.onDetachedFromWindow()
    }
}
