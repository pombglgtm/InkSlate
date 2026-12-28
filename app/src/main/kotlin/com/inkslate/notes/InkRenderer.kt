package com.inkslate.notes

import android.graphics.*
import android.util.LruCache
import androidx.graphics.lowlatency.CanvasFrontBufferedRenderer
import com.inkslate.canvas.*
import androidx.core.graphics.withClip
import kotlin.math.*

internal data class Sheet(val pane: DocumentPaneSession?,val transform: ViewportTransform,
    val width: Float,val height: Float,val template: PageTemplate,val selected: Bounds?,val damaged: Boolean)
internal data class Frame(val sheets: List<Sheet>,val dark: Boolean)
internal data class Segment(val gesture: Long,val sheet: Sheet,val ink: StrokeElement,val forecast: StrokeElement?,val dark: Boolean)

internal class InkRenderer : CanvasFrontBufferedRenderer.Callback<Segment> {
    @Volatile var frame = Frame(emptyList(),false)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val paths = object : LruCache<String,Pair<StrokeElement,Path>>(100000) {
        override fun sizeOf(key: String,value: Pair<StrokeElement,Path>) = value.first.points.size + 24
    }
    private var lastGeneration = -1L
    private val trail = mutableListOf<StrokeElement>()
    private var prediction: Bounds? = null
    private var trailIndex = SpatialIndex()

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
    private fun path(s: StrokeElement): Path {
        val smooth = Brush.smooth(s.points)
        return if (s.brushType == BrushType.FOUNTAIN_PEN) line(Brush.ribbon(s,smooth),true)
        else line(smooth.map { it.pos },false)
    }
    private fun stroke(canvas: Canvas,s: StrokeElement,dark: Boolean,cache: Boolean) {
        paint.reset()
        paint.isAntiAlias = true
        paint.color = inkColor(s.colorArgb,dark)
        paint.alpha = (Color.alpha(s.colorArgb)*s.alpha).roundToInt()
        paint.strokeJoin = Paint.Join.ROUND
        paint.strokeCap = if (s.brushType == BrushType.HIGHLIGHTER) Paint.Cap.BUTT else Paint.Cap.ROUND
        paint.strokeWidth = s.baseWidth
        val p = s.points.first()
        if (s.points.size == 1 || (s.points.size == 2 && s.points.last().pos == p.pos)) {
            canvas.drawCircle(p.x,p.y,Brush.width(s,p)/2,paint)
            return
        }
        if (s.brushType != BrushType.FOUNTAIN_PEN) paint.style = Paint.Style.STROKE
        val shape = if (!cache) path(s) else paths.get(s.id)?.takeIf { it.first === s }?.second
            ?: path(s).also { paths.put(s.id,s to it) }
        canvas.drawPath(shape,paint)
    }
    private fun beginPage(canvas: Canvas,sheet: Sheet) {
        canvas.save()
        val tr = sheet.transform
        canvas.translate(tr.offset.x,tr.offset.y)
        canvas.scale(tr.scale,tr.scale)
        canvas.clipRect(0f,0f,sheet.width,sheet.height)
    }
    override fun onDrawFrontBufferedLayer(canvas: Canvas,bufferWidth: Int,bufferHeight: Int,param: Segment) {
        val epoch = param.gesture
        if (lastGeneration != epoch) {
            trail.clear()
            trailIndex = SpatialIndex()
            prediction = null
            lastGeneration = epoch
        }
        beginPage(canvas,param.sheet)
        // Restore only the old prediction's dirty rectangle, including real ink under it.
        prediction?.let { b ->
            canvas.withClip(b.l,b.t,b.r,b.b) {
                drawColor(Color.TRANSPARENT,PorterDuff.Mode.CLEAR)
                for (id in trailIndex.queryRect(b)) stroke(this,trail[id.toInt()],param.dark,false)
            }
        }
        trailIndex.insert(trail.size.toString(),param.ink.bounds)
        trail.add(param.ink)
        stroke(canvas,param.ink,param.dark,false)
        prediction = param.forecast?.bounds?.expand(2f/param.sheet.transform.scale)
        param.forecast?.let { stroke(canvas,it,param.dark,false) }
        canvas.restore()
    }

    private fun paper(canvas: Canvas,sheet: Sheet,visible: Bounds,dark: Boolean) {
        canvas.drawColor(if (dark) 0xff22282f.toInt() else 0xfffffefa.toInt())
        paint.reset()
        paint.color = if (dark) 0xff3c4953.toInt() else 0xffdce4e7.toInt()
        paint.strokeWidth = 1f
        val startX = (visible.l.coerceAtLeast(0f)/32).toInt()
        val startY = (visible.t.coerceAtLeast(0f)/32).toInt()
        val endX = (min(visible.r,sheet.width)/32).toInt()
        val endY = (min(visible.b,sheet.height)/32).toInt()
        when (sheet.template) {
            PageTemplate.BLANK -> Unit
            PageTemplate.DOTTED -> for (x in startX..endX) for (y in startY..endY)
                canvas.drawCircle(x*32f,y*32f,1.7f,paint)
            else -> {
                val cornell = sheet.template == PageTemplate.CORNELL
                val bottom = if (cornell) sheet.height*.8f else sheet.height
                for (y in startY..endY) if (y*32f <= bottom)
                    canvas.drawLine(0f,y*32f,sheet.width,y*32f,paint)
                if (sheet.template == PageTemplate.GRID) for (x in startX..endX)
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
        val snapshot = frame
        canvas.drawColor(if (snapshot.dark) 0xff10151b.toInt() else 0xffe4eaed.toInt())
        for (sheet in snapshot.sheets) {
            val tr = sheet.transform
            val visible = Bounds.of(listOf(tr.world(Vec2(0f,0f)),tr.world(Vec2(bufferWidth.toFloat(),bufferHeight.toFloat()))))
            beginPage(canvas,sheet)
            paper(canvas,sheet,visible,snapshot.dark)
            if (sheet.pane == null) {
                paint.textSize = 22f
                paint.color = Color.GRAY
                canvas.drawText(if (sheet.damaged) "此页损坏，已保护原件" else "正在读取…",32f,64f,paint)
            } else {
                val strokes = sheet.pane.visible(visible).filterIsInstance<StrokeElement>()
                for (highlight in listOf(true,false)) for (s in strokes)
                    if ((s.brushType == BrushType.HIGHLIGHTER) == highlight) stroke(canvas,s,snapshot.dark,true)
                sheet.selected?.let {
                    paint.reset()
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = 2f/tr.scale
                    paint.color = 0xff3983dc.toInt()
                    canvas.drawRect(it.l,it.t,it.r,it.b,paint)
                }
            }
            canvas.restore()
        }
    }
}
