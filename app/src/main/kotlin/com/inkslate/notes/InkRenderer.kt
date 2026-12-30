package com.inkslate.notes

import android.graphics.*
import android.util.LruCache
import androidx.graphics.lowlatency.CanvasFrontBufferedRenderer
import androidx.graphics.surface.SurfaceControlCompat
import com.inkslate.canvas.*
import com.inkslate.pdf.*
import androidx.core.graphics.withClip
import java.util.concurrent.CancellationException
import java.util.concurrent.Executor
import kotlin.math.*

internal data class Sheet(val pane: DocumentPaneSession?,val transform: ViewportTransform,
    val width: Float,val height: Float,val template: PageTemplate,val selected: Bounds?,val damaged: Boolean,
    val pdf: PdfTiles? = null, val keys: List<PdfRasterKey> = emptyList(),
    val infinite: Boolean = false, val images: SceneImages? = null, val selectedBox: BoxElement? = null,
    val hiddenId: String? = null,val crop: CropMode? = null)
internal data class Frame(val sheets: List<Sheet>,val dark: Boolean,val revision: Int)

internal inline fun guardRender(failed: (Throwable) -> Unit, draw: () -> Unit) {
    try { draw() }
    catch (e: CancellationException) { throw e }
    catch (e: Exception) { failed(e) }
    catch (e: OutOfMemoryError) { failed(e) }
    catch (e: StackOverflowError) { failed(e) }
}

internal class InkRenderer(
    val presented: (Long) -> Unit = {},
    private val failed: (String, Throwable) -> Unit = { _, _ -> }
) : PagePainter(), CanvasFrontBufferedRenderer.Callback<Segment> {
    @Volatile var frame = Frame(emptyList(),false,-1)
    @Volatile var submission = 0L
    // Both graphics callbacks run on AndroidX's renderer thread. A Surface redraw can also
    // draw a scene, so latch the ticket at draw time, never from a later UI submission.
    private val recorded = ArrayDeque<Long>()
    private val direct = Executor { it.run() }
    val front = FrontGeometry()
    private data class Shape(val path: Path,val fill: Boolean)
    private val paths = object : LruCache<String,Pair<StrokeElement,Shape>>(240000) {
        override fun sizeOf(key: String,value: Pair<StrokeElement,Shape>) = value.first.points.size + 24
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
        if (pen.brush == BrushType.DASHED) paint.pathEffect = DashPathEffect(dashPattern(pen.width),0f)
        if (committed && !dark && pen.brush == BrushType.HIGHLIGHTER) paint.blendMode = BlendMode.MULTIPLY
        canvas.drawPath(shape.path,paint)
    }

    /** Draw PDF pixels before entering the world-space transform used by ink and selection. */
    private fun drawPdf(canvas: Canvas, sheet: Sheet, dark: Boolean) {
        val pdf = sheet.pdf ?: return
        val tr = sheet.transform
        val origin = tr.offset
        val w = sheet.width * tr.scale
        val h = sheet.height * tr.scale
        val depth = canvas.save()
        try {
            if (!canvas.clipRect(origin.x, origin.y, origin.x + w, origin.y + h)) return
            canvas.drawColor(Color.WHITE)
            paint.reset()
            val ready = sheet.keys.mapNotNull { pdf.drawable(it) }.filter { (key, image) ->
                !image.isRecycled && image.width == key.width && image.height == key.height
            }
            val complete = ready.any { !it.first.preview } &&
                ready.count { !it.first.preview } == sheet.keys.count { !it.preview }
            for ((key, image) in ready) {
                if (key.preview && complete) continue
                when (key) {
                    is PdfPatch -> {
                        val dst = key.destination
                        val crop = key.clip
                        paint.isFilterBitmap = key.quality != PdfQuality.STANDARD
                        canvas.withClip(crop.left, crop.top, crop.right, crop.bottom) {
                            drawBitmap(image, null, Rect(dst.left, dst.top, dst.right, dst.bottom), paint)
                        }
                    }
                    is PdfTileKey -> {
                        // The moving preview and exceptional coarse tiles still need interpolation.
                        paint.isFilterBitmap = true
                        val dx = w / key.fullWidth
                        val dy = h / key.fullHeight
                        val dst = RectF(origin.x + key.x * dx, origin.y + key.y * dy,
                            origin.x + (key.x + key.width) * dx, origin.y + (key.y + key.height) * dy)
                        val layer = canvas.save()
                        try {
                            if (key.preview) for ((other, _) in ready) if (other is PdfPatch) {
                                val r = other.clip
                                canvas.clipOutRect(r.left, r.top, r.right, r.bottom)
                            }
                            canvas.drawBitmap(image, null, dst, paint)
                        } finally { canvas.restoreToCount(layer) }
                    }
                }
            }
            if (dark) canvas.drawColor(0x2a08111a)
        } finally { canvas.restoreToCount(depth) }
    }

    private fun stroke(canvas: Canvas,s: StrokeElement,dark: Boolean) {
        val pen = Preset(s.brushType,s.colorArgb,s.baseWidth)
        val geometry = paths.get(s.id)?.takeIf { it.first === s }?.second
            ?: shape(pen,Brush.part(s.points)).also { paths.put(s.id,s to it) }
        drawInk(canvas,InkStyle(pen,s.alpha),geometry,dark,committed=true)
    }

    override fun onDrawFrontBufferedLayer(canvas: Canvas,bufferWidth: Int,bufferHeight: Int,param: Segment) {
        guardRender({ failed("front", it) }) {
            val preview = param.preview as? Preview.Trace ?: return
            val plan = front.plan(param) ?: return
            page(canvas, bufferWidth, bufferHeight, param.transform, param.width, param.height,param.infinite) {
                val box = plan.dirty
                if (box.l >= box.r || box.t >= box.b) return
                canvas.withClip(box.l,box.t,box.r,box.b) {
                    drawColor(Color.TRANSPARENT,PorterDuff.Mode.CLEAR)
                    for (part in plan.parts)
                        drawInk(this,preview.style,shape(preview.style.pen,part),param.dark)
                }
            }
        }
    }

    private fun paper(canvas: Canvas,sheet: Sheet,visible: Bounds,dark: Boolean) {
        canvas.drawColor(if (dark) 0xff22282f.toInt() else 0xfffffefa.toInt())
        paint.reset()
        paint.color = if (dark) 0xff3c4953.toInt() else 0xffdce4e7.toInt()
        paint.strokeWidth = 1f
        if (sheet.infinite) {
            val scale = sheet.transform.scale
            val grid = InfiniteCanvas.grid(sheet.transform,Vec2(visible.width*scale,visible.height*scale))
            val gap = grid.spacing
            paint.strokeWidth = max(1f,.85f/scale)
            if (sheet.template == PageTemplate.DOTTED) {
                val dots = FloatArray(grid.columns.count()*grid.rows.count()*2)
                var n = 0
                for (x in grid.columns) for (y in grid.rows) {
                    dots[n++] = x*gap
                    dots[n++] = y*gap
                }
                paint.strokeCap = Paint.Cap.ROUND
                paint.strokeWidth = max(3.4f,2f/scale)
                canvas.drawPoints(dots,paint)
            } else if (sheet.template != PageTemplate.BLANK) {
                for (y in grid.rows) canvas.drawLine(visible.l,y*gap,visible.r,y*gap,paint)
                if (sheet.template == PageTemplate.GRID)
                    for (x in grid.columns) canvas.drawLine(x*gap,visible.t,x*gap,visible.b,paint)
            }
            return
        }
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
        guardRender({ failed("scene", it) }) {
            recorded.addLast(submission)
            front.dropFinished()
            if (bufferWidth > 0 && bufferHeight > 0) drawScene(canvas, bufferWidth, bufferHeight, frame)
        }
    }

    override fun onMultiBufferedLayerRenderComplete(
        frontBufferedLayerSurfaceControl: SurfaceControlCompat,
        multiBufferedLayerSurfaceControl: SurfaceControlCompat,
        transaction: SurfaceControlCompat.Transaction
    ) {
        val id = recorded.removeFirstOrNull() ?: return
        if (id == 0L) return
        guardRender({ failed("transaction", it) }) {
            transaction.addTransactionCommittedListener(direct, object : SurfaceControlCompat.TransactionCommittedListener {
                override fun onTransactionCommitted() = presented(id)
            })
        }
    }

    internal fun drawScene(canvas: Canvas, bufferWidth: Int, bufferHeight: Int, snapshot: Frame) {
        canvas.drawColor(if (snapshot.dark) 0xff10151b.toInt() else 0xffe4eaed.toInt())
        for (sheet in snapshot.sheets) {
            val tr = sheet.transform
            if (sheet.pdf != null) drawPdf(canvas, sheet, snapshot.dark)
            page(canvas, bufferWidth, bufferHeight, tr, sheet.width, sheet.height,sheet.infinite) {
                val visible = Bounds.of(listOf(tr.world(Vec2(0f,0f)),tr.world(Vec2(bufferWidth.toFloat(),bufferHeight.toFloat()))))
                if (sheet.pdf == null) paper(canvas,sheet,visible,snapshot.dark)
                if (sheet.pane == null) {
                    paint.textSize = 22f
                    paint.color = Color.GRAY
                    canvas.drawText(if (sheet.damaged) "此页损坏，已保护原件" else "正在读取…",32f,64f,paint)
                } else {
                    val dark = snapshot.dark && sheet.pdf == null
                    for (s in sheet.pane.visible(visible)) {
                        if (s.id == sheet.hiddenId) continue
                        when (s) {
                            is StrokeElement -> if (s.brushType != BrushType.LASER) stroke(canvas,s,dark)
                            is BoxElement -> content(canvas,s,dark,sheet.images,
                                sheet.crop != null && s.id == sheet.selectedBox?.id)
                        }
                    }
                    sheet.selected?.let { selection(canvas,it,tr.scale) }
                    sheet.selectedBox?.let { controls(canvas,it,tr.scale,sheet.crop) }
                }
            }
        }
    }
}

/** Each drawing thread owns a painter. Never share mutable Paint or Path instances across views. */
internal open class PagePainter {
    protected val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    protected fun inkColor(color: Int,dark: Boolean): Int {
        if (!dark || Color.luminance(color) >= .38f) return color
        fun lift(v: Int) = 148 + v*107/255
        return Color.argb(Color.alpha(color),lift(Color.red(color)),lift(Color.green(color)),lift(Color.blue(color)))
    }
    protected fun line(points: List<Vec2>,closed: Boolean) = Path().apply {
        moveTo(points.first().x,points.first().y)
        for (i in 1..points.lastIndex) lineTo(points[i].x,points[i].y)
        if (closed) close()
    }
    protected fun selection(canvas: Canvas,box: Bounds,scale: Float) {
        paint.reset()
        paint.isAntiAlias = true
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2f/scale
        paint.color = 0xff3983dc.toInt()
        canvas.drawRect(box.l,box.t,box.r,box.b,paint)
    }

    protected fun content(canvas: Canvas,item: BoxElement,dark: Boolean,images: SceneImages?,uncropped: Boolean) {
        when (item) {
            is TextElement -> RichDrawing.text(canvas,item,inkColor(item.colorArgb,dark))
            is ShapeElement -> RichDrawing.shape(canvas,item,inkColor(item.colorArgb,dark))
            is ImageElement -> RichDrawing.image(canvas,
                if (uncropped) item.copy(cropRect=null,cropPolygon=null) else item,images?.get(item.assetName))
            is ExcerptCardElement -> RichDrawing.card(canvas,item,images?.get(item.assetName))
        }
    }

    protected fun controls(canvas: Canvas,item: BoxElement,scale: Float,crop: CropMode?,trace: List<Vec2> = emptyList()) {
        paint.reset()
        paint.isAntiAlias = true
        paint.color = 0xff247be2.toInt()
        paint.strokeWidth = 2f/scale
        paint.style = Paint.Style.STROKE
        val handles = if (item is ImageElement && crop != null) {
            val nodes = item.cropHandles()
            val mask = if (crop == CropMode.RECTANGLE) nodes.take(4) else trace.ifEmpty { item.outline }
            val path = line(mask,trace.isEmpty()).apply { fillType = Path.FillType.EVEN_ODD }
            if (mask.size >= 3) {
                val saved = canvas.save()
                try {
                    canvas.clipPath(line(item.handles(),true))
                    canvas.clipOutPath(path)
                    canvas.drawColor(0x660a1735)
                } finally { canvas.restoreToCount(saved) }
            }
            canvas.drawPath(path,paint)
            if (crop == CropMode.RECTANGLE) nodes else emptyList()
        } else item.handles()
        for (point in handles) {
            paint.style = Paint.Style.FILL
            paint.color = Color.WHITE
            canvas.drawCircle(point.x,point.y,6f/scale,paint)
            paint.color = 0xff247be2.toInt()
            paint.style = Paint.Style.STROKE
            canvas.drawCircle(point.x,point.y,6f/scale,paint)
        }
    }

    protected inline fun page(canvas: Canvas, bufferWidth: Int, bufferHeight: Int,
        tr: ViewportTransform, width: Float, height: Float, infinite: Boolean, draw: () -> Unit) {
        if (bufferWidth <= 0 || bufferHeight <= 0 || width !in 1f..100000f || height !in 1f..100000f) return
        // Reject offscreen pages before passing large translations to Skia.
        if (!infinite && (tr.offset.x >= bufferWidth || tr.offset.y >= bufferHeight ||
            tr.offset.x + width * tr.scale <= 0f || tr.offset.y + height * tr.scale <= 0f)) return
        val depth = canvas.save()
        try {
            canvas.translate(tr.offset.x,tr.offset.y)
            canvas.scale(tr.scale,tr.scale)
            if (infinite || canvas.clipRect(0f,0f,width,height)) draw()
        } finally {
            canvas.restoreToCount(depth)
        }
    }

    fun drawPreview(canvas: Canvas,width: Int,height: Int,packet: Segment,trail: Path? = null) {
        page(canvas,width,height,packet.transform,packet.width,packet.height,packet.infinite) {
            when (val preview = packet.preview) {
                is Preview.Object -> {
                    content(canvas,preview.element,packet.dark,packet.images,preview.crop != null)
                    if (preview.editing) controls(canvas,preview.element,packet.transform.scale,preview.crop,preview.outline)
                }
                is Preview.Drag -> selection(canvas,preview.bounds,packet.transform.scale)
                is Preview.Trace -> {
                    // Only the lasso and eraser guides use a regular View path.
                    paint.reset()
                    paint.isAntiAlias = true
                    paint.style = Paint.Style.STROKE
                    paint.strokeCap = Paint.Cap.ROUND
                    paint.strokeJoin = Paint.Join.ROUND
                    paint.strokeWidth = preview.style.pen.width
                    paint.color = inkColor(preview.style.pen.color,packet.dark)
                    paint.alpha = (Color.alpha(paint.color)*preview.style.alpha).roundToInt()
                    canvas.drawPath(checkNotNull(trail),paint)
                }
            }
        }
    }
}
