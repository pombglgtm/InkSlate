package com.inkslate.pdf

import android.graphics.*
import com.inkslate.canvas.*
import kotlin.math.roundToInt

fun dashPattern(width: Float) = floatArrayOf(width*3.5f,width*2.75f)

private fun polyline(points: List<Vec2>) = Path().apply {
    moveTo(points[0].x,points[0].y)
    for (i in 1..points.lastIndex) lineTo(points[i].x,points[i].y)
}

internal data class GlyphRun(val value: String,val x: Float,val baseline: Float,val paint: Paint)
internal data class ListMarker(val line: Int,val box: Bounds,val checked: Boolean?) {
    val tick get() = listOf(Vec2(box.l+box.width*.2f,box.t+box.height*.5f),
        Vec2(box.l+box.width*.44f,box.t+box.height*.76f),Vec2(box.l+box.width*.84f,box.t+box.height*.23f))
    val weight get() = box.width*.095f
}

/** Unrotated world coordinates, shared by hit testing, the editor, PNG and PDF. */
internal class RichLayout(element: TextElement) {
    val runs = mutableListOf<GlyphRun>()
    val markers = mutableListOf<ListMarker>()

    init {
        var y = element.y
        val bottom = element.frame.b
        for ((index,line) in Markdown.parse(element.markdownText).withIndex()) {
            if (y >= bottom) break
            val size = element.fontSize * when (line.heading) {
                1 -> 1.6f
                2 -> 1.35f
                3 -> 1.15f
                else -> 1f
            }
            val left = if (line.bullet || line.checked != null) {
                val box = Bounds(element.x+size*.08f,y+size*.24f,element.x+size*.9f,y+size*1.06f)
                markers += ListMarker(index,box,line.checked)
                element.x+size*1.28f
            } else element.x
            var x = left
            for (span in line.runs) {
                if (left >= element.frame.r || y >= bottom) break
                val bold = span.bold || line.heading > 0
                val face = when {
                    bold && span.italic -> Typeface.BOLD_ITALIC
                    bold -> Typeface.BOLD
                    span.italic -> Typeface.ITALIC
                    else -> Typeface.NORMAL
                }
                val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG).apply {
                    typeface = Typeface.create(Typeface.DEFAULT,face)
                    textSize = size
                    color = element.colorArgb
                }
                val value = span.text
                var start = 0
                while (start < value.length && y < bottom) {
                    val available = (element.frame.r-x).coerceAtLeast(0f)
                    var end = start + paint.breakText(value,start,value.length,true,available,null)
                    if (end in 1 until value.length && value[end-1].isHighSurrogate()) end--
                    if (end <= start) {
                        if (x > left) { x = left; y += size*1.35f; continue }
                        end = value.offsetByCodePoints(start,1)
                    }
                    runs += GlyphRun(value.substring(start,end),x,y+size,paint)
                    x += paint.measureText(value,start,end)
                    start = end
                    if (start < value.length) { x = left; y += size*1.35f }
                }
            }
            y += size*1.35f
        }
    }
}

fun TextElement.taskAt(world: Vec2): Int? {
    val p = toLocal(world)
    if (p !in frame) return null
    return RichLayout(this).markers.firstOrNull { it.checked != null && p in it.box.expand(it.box.width*.2f) }?.line
}

object RichDrawing {
    fun shape(canvas: Canvas,shape: ShapeElement,color: Int = shape.colorArgb) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            alpha = (Color.alpha(color)*shape.alpha).roundToInt()
            style = Paint.Style.STROKE
            strokeWidth = shape.lineWidth
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            if (shape.brushType == BrushType.DASHED) pathEffect = DashPathEffect(dashPattern(strokeWidth),0f)
        }
        for (path in shape.figure.paths()) canvas.drawPath(polyline(path),paint)
    }

    fun text(canvas: Canvas,text: TextElement,color: Int = text.colorArgb) {
        val saved = canvas.save()
        try {
            canvas.rotate(text.rotationDeg,text.frame.center.x,text.frame.center.y)
            if (!canvas.clipRect(text.x,text.y,text.frame.r,text.frame.b)) return
            val layout = RichLayout(text)
            val marker = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
            for (m in layout.markers) {
                val box = m.box
                if (m.checked == null) {
                    marker.style = Paint.Style.FILL
                    canvas.drawCircle(box.center.x,box.center.y,box.width*.18f,marker)
                } else {
                    marker.style = Paint.Style.STROKE
                    marker.strokeWidth = m.weight
                    canvas.drawRect(box.l,box.t,box.r,box.b,marker)
                    if (m.checked) canvas.drawPath(polyline(m.tick),marker)
                }
            }
            for (run in layout.runs) {
                run.paint.color = color
                canvas.drawText(run.value,run.x,run.baseline,run.paint)
            }
        } finally { canvas.restoreToCount(saved) }
    }

    fun card(canvas: Canvas,item: ExcerptCardElement,bitmap: Bitmap?) {
        val (photo,label) = item.parts()
        image(canvas,photo,bitmap)
        val path = polyline(label.frame.corners.map { label.toWorld(it) }).apply { close() }
        canvas.drawPath(path,Paint().apply { color = CARD_BAND })
        text(canvas,label)
    }

    private val bitmapPaint = ThreadLocal.withInitial { Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG) }

    fun image(canvas: Canvas,element: ImageElement,bitmap: Bitmap?) {
        val saved = canvas.save()
        try {
            if (element.cropRect != null || element.cropPolygon != null) {
                val clip = polyline(element.outline).apply { close(); fillType = Path.FillType.EVEN_ODD }
                if (!canvas.clipPath(clip)) return
            }
            canvas.rotate(element.rotationDeg,element.frame.center.x,element.frame.center.y)
            val rect = RectF(element.x,element.y,element.frame.r,element.frame.b)
            if (bitmap == null) {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x7f94a9bd }
                canvas.drawRect(rect,paint)
                paint.color = 0xff64778b.toInt()
                paint.strokeWidth = element.width*.01f
                canvas.drawLine(rect.left,rect.top,rect.right,rect.bottom,paint)
                canvas.drawLine(rect.right,rect.top,rect.left,rect.bottom,paint)
            } else canvas.drawBitmap(bitmap,null,rect,bitmapPaint.get())
        } finally { canvas.restoreToCount(saved) }
    }
}

internal val CARD_BAND = 0xffe3edf9.toInt()
internal fun ExcerptCardElement.parts(): Pair<ImageElement,TextElement> {
    val band = minOf(height*.28f,width*.09f)
    fun part(top: Float,bottom: Float): Bounds {
        val rect = Bounds(x,top,frame.r,bottom)
        val delta = toWorld(rect.center)-rect.center
        return Bounds(rect.l+delta.x,top+delta.y,rect.r+delta.x,bottom+delta.y)
    }
    val size = (band*.69f).coerceIn(.1f,2048f)
    val title = sourceTitle.take(10).replace(Regex("[*#_\\r\\n]")," ")
    val caption = "P."+(sourcePageIndex+1)+" · "+title
    return asImage().copy(frame=part(y,frame.b-band)) to
        TextElement(id,part(frame.b-band,frame.b),0xff16385c.toInt(),zIndex,caption,rotation,size)
}
