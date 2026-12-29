package com.inkslate.notes

import android.graphics.*
import android.util.LruCache
import androidx.graphics.lowlatency.CanvasFrontBufferedRenderer
import com.inkslate.canvas.*
import com.inkslate.pdf.*
import androidx.core.graphics.withClip
import kotlin.math.*

internal data class Sheet(val pane: DocumentPaneSession?,val transform: ViewportTransform,
    val width: Float,val height: Float,val template: PageTemplate,val selected: Bounds?,val damaged: Boolean,
    val pdf: PdfTiles? = null, val keys: List<PdfTileKey> = emptyList())
internal data class Frame(val sheets: List<Sheet>,val dark: Boolean,val revision: Int)

internal class InkRenderer : CanvasFrontBufferedRenderer.Callback<Segment> {
    @Volatile var frame = Frame(emptyList(),false,-1)
    val front = FrontGeometry()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private data class Shape(val path: Path,val fill: Boolean)
    private val paths = object : LruCache<String,Pair<StrokeElement,Shape>>(240000) {
        override fun sizeOf(key: String,value: Pair<StrokeElement,Shape>) = value.first.points.size + 24
    }

    private fun inkColor(color: Int,dark: Boolean): Int {
        if (!dark || Color.luminance(color) >= .38f) return color
        fun lift(v: Int) = 148 + v*107/255
        return Color.argb(Color.alpha(color),lift(Color.red(color)),lift(Color.green(color)),lift(Color.blue(color)))
    }
    private fun line(points: List<Vec2>,closed: Boolean) = Path().apply {
        moveTo(points.first().x,points.first().y)
        for (i in 1..points.lastIndex) lineTo(points[i].x,points[i].y)
        if (closed) close()
    }
    private fun shape(pen: Preset,part: Brush.Part): Shape = when (val geometry = pen.path(part)) {
        is InkPath.Dot -> Shape(Path().apply {
            addCircle(geometry.center.x,geometry.center.y,geometry.radius,Path.Direction.CW)
        },true)
        is InkPath.Line -> Shape(line(geometry.vertices,geometry.closed),geometry.closed)
    }

    private fun drawInk(canvas: Canvas,style: InkStyle,shape: Shape,dark: Boolean,committed: Boolean = false) {
        val pen = style.pen
        paint.reset()
        paint.isAntiAlias = true
        paint.color = inkColor(pen.color,dark)
        paint.alpha = (Color.alpha(pen.color)*style.alpha).roundToInt()
        paint.strokeJoin = Paint.Join.ROUND
        paint.strokeCap = if (pen.brush == BrushType.HIGHLIGHTER) Paint.Cap.BUTT else Paint.Cap.ROUND
        paint.strokeWidth = pen.width
        paint.style = if (shape.fill) Paint.Style.FILL else Paint.Style.STROKE
        if (committed && !dark && pen.brush == BrushType.HIGHLIGHTER) paint.blendMode = BlendMode.MULTIPLY
        canvas.drawPath(shape.path,paint)
    }

    private fun drawPdf(canvas: Canvas, sheet: Sheet, dark: Boolean) {
        val pdf = sheet.pdf ?: return
        canvas.drawColor(Color.WHITE)
        paint.reset()
        paint.isFilterBitmap = true
        for (key in sheet.keys) {
            val bitmap = pdf.peek(key) ?: continue
            val dx = sheet.width / key.fullWidth
            val dy = sheet.height / key.fullHeight
            canvas.drawBitmap(bitmap, null, RectF(key.x * dx, key.y * dy,
                (key.x + key.width) * dx, (key.y + key.height) * dy), paint)
        }
        if (dark) canvas.drawColor(0x2a08111a)
    }

    private fun stroke(canvas: Canvas,s: StrokeElement,dark: Boolean) {
        val pen = Preset(s.brushType,s.colorArgb,s.baseWidth)
        val geometry = paths.get(s.id)?.takeIf { it.first === s }?.second
            ?: shape(pen,Brush.part(s.points)).also { paths.put(s.id,s to it) }
        drawInk(canvas,InkStyle(pen,s.alpha),geometry,dark,committed=true)
    }

    private fun selection(canvas: Canvas,box: Bounds,scale: Float) {
        paint.reset()
        paint.isAntiAlias = true
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2f/scale
        paint.color = 0xff3983dc.toInt()
        canvas.drawRect(box.l,box.t,box.r,box.b,paint)
    }

    private fun beginPage(canvas: Canvas,tr: ViewportTransform,width: Float,height: Float) {
        canvas.save()
        canvas.translate(tr.offset.x,tr.offset.y)
        canvas.scale(tr.scale,tr.scale)
        canvas.clipRect(0f,0f,width,height)
    }

    override fun onDrawFrontBufferedLayer(canvas: Canvas,bufferWidth: Int,bufferHeight: Int,param: Segment) {
        val plan = front.plan(param) ?: return
        beginPage(canvas,param.transform,param.width,param.height)
        val box = plan.dirty
        canvas.withClip(box.l,box.t,box.r,box.b) {
            drawColor(Color.TRANSPARENT,PorterDuff.Mode.CLEAR)
            when (val preview = param.preview) {
                is Preview.Drag -> selection(this,checkNotNull(plan.selection),param.transform.scale)
                is Preview.Trace -> for (part in plan.parts)
                    drawInk(this,preview.style,shape(preview.style.pen,part),param.dark)
            }
        }
        canvas.restore()
    }

    private fun paper(canvas: Canvas,sheet: Sheet,visible: Bounds,dark: Boolean) {
        canvas.drawColor(if (dark) 0xff22282f.toInt() else 0xfffffefa.toInt())
        paint.reset()
        paint.color = if (dark) 0xff3c4953.toInt() else 0xffdce4e7.toInt()
        paint.strokeWidth = 1f
        val columns = templateTicks(visible.l,visible.r,sheet.width)
        val rows = templateTicks(visible.t,visible.b,sheet.height)
        when (sheet.template) {
            PageTemplate.BLANK -> Unit
            PageTemplate.DOTTED -> for (x in columns) for (y in rows)
                canvas.drawCircle(x*32f,y*32f,1.7f,paint)
            else -> {
                val cornell = sheet.template == PageTemplate.CORNELL
                val bottom = if (cornell) sheet.height*.8f else sheet.height
                for (y in rows) if (y*32f <= bottom)
                    canvas.drawLine(0f,y*32f,sheet.width,y*32f,paint)
                if (sheet.template == PageTemplate.GRID) for (x in columns)
                    canvas.drawLine(x*32f,0f,x*32f,sheet.height,paint)
                if (cornell) {
                    paint.color = 0xffbd7980.toInt()
                    canvas.drawLine(sheet.width*.27f,0f,sheet.width*.27f,bottom,paint)
                    canvas.drawLine(0f,bottom,sheet.width,bottom,paint)
                }
            }
        }
    }

    override fun onDrawMultiBufferedLayer(canvas: Canvas,bufferWidth: Int,bufferHeight: Int,params: Collection<Segment>) {
        front.dropFinished()
        val snapshot = frame
        canvas.drawColor(if (snapshot.dark) 0xff10151b.toInt() else 0xffe4eaed.toInt())
        for (sheet in snapshot.sheets) {
            val tr = sheet.transform
            val visible = Bounds.of(listOf(tr.world(Vec2(0f,0f)),tr.world(Vec2(bufferWidth.toFloat(),bufferHeight.toFloat()))))
            beginPage(canvas,tr,sheet.width,sheet.height)
            if (sheet.pdf != null) drawPdf(canvas,sheet,snapshot.dark)
            else paper(canvas,sheet,visible,snapshot.dark)
            if (sheet.pane == null) {
                paint.textSize = 22f
                paint.color = Color.GRAY
                canvas.drawText(if (sheet.damaged) "此页损坏，已保护原件" else "正在读取…",32f,64f,paint)
            } else {
                val strokes = sheet.pane.visible(visible).filterIsInstance<StrokeElement>()
                for (highlight in listOf(true,false)) for (s in strokes)
                    if ((s.brushType == BrushType.HIGHLIGHTER) == highlight) stroke(canvas,s,snapshot.dark && sheet.pdf == null)
                sheet.selected?.let { selection(canvas,it,tr.scale) }
            }
            canvas.restore()
        }
    }
}
