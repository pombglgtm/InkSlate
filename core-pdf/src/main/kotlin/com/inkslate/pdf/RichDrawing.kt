package com.inkslate.pdf

import android.graphics.*
import com.inkslate.canvas.*
import kotlin.math.*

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
        val lines = Markdown.parse(element.markdownText)
        val inset = element.cardInset
        val fits = arrange(element,lines,inset)
        if (inset > 0f && (!fits || inkBottom(element) > element.frame.b-inset)) {
            // Tight cards must not lose a glyph or a whole line to decoration. Wrap
            // at the original width, then use only the space each row can spare.
            runs.clear()
            markers.clear()
            arrange(element,lines,0f)
            val dy = min(inset,(element.frame.b-inkBottom(element))/2f)
            if (dy > 0f) {
                for (i in runs.indices) runs[i] = runs[i].copy(baseline=runs[i].baseline+dy)
                for (i in markers.indices) markers[i] = markers[i].copy(box=markers[i].box.move(Vec2(0f,dy)))
            }
        }
    }

    private fun inkBottom(element: TextElement) = maxOf(
        runs.lastOrNull()?.let { it.baseline+it.paint.descent() } ?: element.y,
        markers.lastOrNull()?.let { it.box.b+it.weight/2f } ?: element.y)

    private fun arrange(element: TextElement,lines: List<MarkdownLine>,inset: Float): Boolean {
        val x0 = element.x+inset
        val right = element.frame.r-inset
        val extra = element.cardInset-inset
        var y = element.y+inset
        val bottom = element.frame.b-inset
        var fits = true
        for ((index,line) in lines.withIndex()) {
            if (y >= bottom) return false
            val size = element.fontSize * when (line.heading) {
                1 -> 1.6f
                2 -> 1.35f
                3 -> 1.15f
                else -> 1f
            }
            val left = if (line.bullet || line.checked != null) {
                val box = Bounds(x0+size*.08f,y+size*.24f,x0+size*.9f,y+size*1.06f)
                markers += ListMarker(index,box,line.checked)
                x0+size*1.28f
            } else x0
            var x = left
            var firstRun = runs.size
            var firstLine = true
            // Align each visible line after shaping and wrapping. Its bullet or task box
            // moves with the first run, including an otherwise empty task.
            fun finishLine() {
                if (x > right) fits = false
                val spare = (right-x).coerceAtLeast(0f)
                val pad = min(extra,spare/2f)
                val dx = when (element.alignment) {
                    TextAlignment.LEFT -> pad
                    TextAlignment.CENTER -> spare/2f
                    TextAlignment.RIGHT -> spare-pad
                }
                if (dx > 0f) {
                    for (i in firstRun until runs.size) runs[i] = runs[i].copy(x=runs[i].x+dx)
                    if (firstLine && markers.lastOrNull()?.line == index) {
                        val marker = markers.last()
                        markers[markers.lastIndex] = marker.copy(box=marker.box.move(Vec2(dx,0f)))
                    }
                }
                firstLine = false
                firstRun = runs.size
                x = left
                y += size*1.35f
            }
            for (span in line.runs) {
                if (left >= right || y >= bottom) {
                    fits = false
                    break
                }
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
                    val available = (right-x).coerceAtLeast(0f)
                    var end = start + paint.breakText(value,start,value.length,true,available,null)
                    if (end in 1 until value.length && value[end-1].isHighSurrogate()) end--
                    if (end <= start) {
                        if (x > left) { finishLine(); continue }
                        end = value.offsetByCodePoints(start,1)
                    }
                    runs += GlyphRun(value.substring(start,end),x,y+size,paint)
                    x += paint.measureText(value,start,end)
                    start = end
                    if (start < value.length) finishLine()
                }
                if (start < value.length) fits = false
            }
            finishLine()
        }
        return fits
    }
}

fun TextElement.taskAt(world: Vec2): Int? {
    val p = toLocal(world)
    if (p !in frame) return null
    return RichLayout(this).markers.firstOrNull { it.checked != null && p in it.box.expand(it.box.width*.2f) }?.line
}

fun NoteFill.color(dark: Boolean = false): Int? = when (this) {
    NoteFill.TRANSPARENT -> null
    NoteFill.BUTTER -> if (dark) 0xff423921.toInt() else 0xfffff1bd.toInt()
    NoteFill.MINT -> if (dark) 0xff1d3933.toInt() else 0xffdaf4e6.toInt()
    NoteFill.SKY -> if (dark) 0xff203854.toInt() else 0xffdcecff.toInt()
    NoteFill.ROSE -> if (dark) 0xff482d39.toInt() else 0xffffe2e7.toInt()
}

internal val CARD_EDGE = 0xff667789.toInt()
internal val TextElement.cardInset get() =
    if (!border && fill == NoteFill.TRANSPARENT) 0f else minOf(fontSize*.32f,8f,width*.1f,height*.1f)
internal val TextElement.borderWidth get() = minOf((fontSize*.06f).coerceIn(1f,2f),width/2,height/2)
internal val TextElement.borderBox get() = frame.expand(-borderWidth/2)

// Cap the number of stripes even on long strips stretched across an infinite board.
internal val TapeElement.pitch get() = maxOf(.1f,height*.55f,(width+height)/384f)
internal val TapeElement.stripeColor get() = Color.rgb(
    (Color.red(colorArgb)*3+255)/4,(Color.green(colorArgb)*3+255)/4,(Color.blue(colorArgb)*3+255)/4)

internal inline fun TapeElement.stripes(line: (Vec2,Vec2) -> Unit) {
    val step = pitch
    for (i in 0..ceil((width+height)/step).toInt()) {
        val left = x-height+i*step
        line(Vec2(left,frame.b),Vec2(left+height,y))
    }
}

object RichDrawing {
    fun tape(canvas: Canvas,item: TapeElement) = with(item) {
        val saved = canvas.save()
        try {
            canvas.rotate(rotationDeg,frame.center.x,frame.center.y)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = colorArgb }
            if (revealed) paint.alpha = 35
            canvas.drawRect(x,y,frame.r,frame.b,paint)
            if (revealed) {
                paint.style = Paint.Style.STROKE
                paint.alpha = 235
                paint.strokeWidth = minOf(width,height)*.075f
                val dash = maxOf(paint.strokeWidth*3f,(width+height)/512f,.1f)
                paint.pathEffect = DashPathEffect(floatArrayOf(dash,dash*.65f),0f)
                canvas.drawRect(x,y,frame.r,frame.b,paint)
            } else if (style == TapeStyle.STRIPED && canvas.clipRect(x,y,frame.r,frame.b)) {
                paint.color = stripeColor
                paint.strokeWidth = pitch*.23f
                stripes { a,b -> canvas.drawLine(a.x,a.y,b.x,b.y,paint) }
            }
        } finally { canvas.restoreToCount(saved) }
    }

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

    fun text(canvas: Canvas,text: TextElement,color: Int = text.colorArgb,dark: Boolean = false) {
        val saved = canvas.save()
        try {
            canvas.rotate(text.rotationDeg,text.frame.center.x,text.frame.center.y)
            if (!canvas.clipRect(text.x,text.y,text.frame.r,text.frame.b)) return
            text.fill.color(dark)?.let { canvas.drawColor(it) }
            val foreground = if (dark && text.fill != NoteFill.TRANSPARENT && Color.luminance(color) < .45f) {
                fun lift(c: Int) = 182 + 73*c/255
                Color.argb(Color.alpha(color),lift(Color.red(color)),lift(Color.green(color)),lift(Color.blue(color)))
            } else color
            val layout = RichLayout(text)
            val marker = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = foreground }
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
                run.paint.color = foreground
                canvas.drawText(run.value,run.x,run.baseline,run.paint)
            }
            if (text.border && text.borderWidth > 0f) {
                val edge = text.borderBox
                marker.style = Paint.Style.STROKE
                marker.color = if (dark) 0xffadbdce.toInt() else CARD_EDGE
                marker.strokeWidth = text.borderWidth
                canvas.drawRect(edge.l,edge.t,edge.r,edge.b,marker)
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
