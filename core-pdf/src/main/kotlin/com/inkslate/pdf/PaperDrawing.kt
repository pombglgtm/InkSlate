package com.inkslate.pdf

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import com.inkslate.canvas.BackgroundMode

/** One centered placement in top-left paper coordinates for the screen, PNG and PDF. */
internal fun paperRect(width: Float,height: Float,imageWidth: Int,imageHeight: Int,mode: BackgroundMode): RectF {
    val sx = width / imageWidth
    val sy = height / imageHeight
    val scale = if (mode == BackgroundMode.FILL) maxOf(sx,sy) else minOf(sx,sy)
    val left = (width - scale * imageWidth) / 2
    val top = (height - scale * imageHeight) / 2
    return RectF(left,top,width-left,height-top)
}

/** Owned by one renderer. Night dimming blends onto the existing dark paper only on screen. */
class PaperDrawing {
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    fun draw(canvas: Canvas,width: Float,height: Float,image: Bitmap,mode: BackgroundMode,dark: Boolean = false) {
        val target = paperRect(width,height,image.width,image.height,mode)
        val depth = canvas.save()
        try {
            canvas.clipRect(0f,0f,width,height)
            paint.alpha = if (dark) 165 else 255
            canvas.drawBitmap(image,null,target,paint)
        } finally {
            canvas.restoreToCount(depth)
        }
    }
}
