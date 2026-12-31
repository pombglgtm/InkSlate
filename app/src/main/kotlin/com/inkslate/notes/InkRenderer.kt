package com.inkslate.notes

import android.graphics.*
import android.util.LruCache
import androidx.graphics.lowlatency.CanvasFrontBufferedRenderer
import androidx.graphics.surface.SurfaceControlCompat
import com.inkslate.canvas.*
import com.inkslate.pdf.*
import com.inkslate.storage.ExcerptDestination
import androidx.core.graphics.withClip
import java.util.concurrent.CancellationException
import java.util.concurrent.Executor
import kotlin.math.*

internal data class Sheet(val pane: DocumentPaneSession?,val transform: ViewportTransform,
    val width: Float,val height: Float,val template: PageTemplate,val selected: Bounds?,val damaged: Boolean,
    val pdf: PdfTiles? = null, val keys: List<PdfTileKey> = emptyList(),
    val infinite: Boolean = false, val images: SceneImages? = null, val selectedBox: BoxElement? = null,
    val hiddenId: String? = null,val crop: CropMode? = null,
    val pose: SelectionFrame? = null,val hiddenIds: Set<String> = emptySet(),val density: Float = 1f,
    val backgroundAssetName: String? = null,val backgroundMode: BackgroundMode = BackgroundMode.FILL,
    val margins: PageMargins = PageMargins(),val baseWidth: Float = width,val baseHeight: Float = height,
    val excerpts: List<ExcerptDestination> = emptyList()) {
    val pdfRect get() = margins.rect(baseWidth,baseHeight)
    // One shared, half-open device-pixel edge for PDF tiles and split ink contrast.
    // Rounding the scaled size separately can expose a line of bare paper.
    fun pdfClip(view: ViewportTransform = margins.contentTransform(transform)): Bounds {
        val origin = view.offset
        val right = (origin.x + baseWidth.toDouble()*view.scale).toFloat()
        val bottom = (origin.y + baseHeight.toDouble()*view.scale).toFloat()
        return Bounds(origin.x.roundToInt().toFloat(),origin.y.roundToInt().toFloat(),
            right.roundToInt().toFloat(),bottom.roundToInt().toFloat())
    }
    fun excerptAt(point: Vec2) = excerpts.asSequence().map { it.link }
        .filter { point in pdfRect.excerptArea(it.rect()) }
        .minByOrNull { it.rect().run { width*height } }
}
internal data class Frame(val sheets: List<Sheet>,val dark: Boolean,val revision: Int,
                          val night: PdfNight = PdfNight.SMART,val showExcerpts: Boolean = true) {
    fun darkInk(sheet: Sheet) = dark && (sheet.pdf == null || night == PdfNight.SMART)
    fun dimClip(sheet: Sheet) = if (dark && night == PdfNight.DIM && sheet.pdf != null &&
        sheet.margins.expanded) sheet.pdfClip() else null
    fun darkInkAt(sheet: Sheet,screen: Vec2) = darkInk(sheet) || dimClip(sheet)?.let { screen !in it } == true
}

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
    private val background = PaperDrawing()
    /** Draw PDF pixels before entering the world-space transform used by ink and selection. */
    private val nightFilter by lazy(LazyThreadSafetyMode.NONE) { ColorMatrixColorFilter(pdfNightMatrix()) }
    private val dimFilter by lazy(LazyThreadSafetyMode.NONE) {
        // Equivalent to the former 0x2a08111a film on opaque PDF pixels, with
        // premultiplied byte offsets. Do not touch the cache or tint the ink.
        val k = 213f / 255f
        ColorMatrixColorFilter(floatArrayOf(
            k,0f,0f,0f,1f,
            0f,k,0f,0f,2f,
            0f,0f,k,0f,4f,
            0f,0f,0f,1f,0f))
    }
    private fun drawPdf(canvas: Canvas, sheet: Sheet, frame: Frame, width: Int, height: Int) {
        val pdf = sheet.pdf ?: return
        val tr = sheet.margins.contentTransform(sheet.transform)
        val clip = sheet.pdfClip(tr)
        val depth = canvas.save()
        try {
            if (!canvas.clipRect(clip.l,clip.t,clip.r,clip.b)) return
            paint.reset()
            when {
                !frame.dark -> canvas.drawColor(Color.WHITE)
                frame.night == PdfNight.SMART -> {
                    canvas.drawColor(NIGHT_PAPER)
                    paint.colorFilter = nightFilter
                }
                else -> {
                    canvas.drawColor(0xffd6d7d9.toInt())
                    paint.colorFilter = dimFilter
                }
            }
            val page = sheet.keys.firstOrNull()?.page ?: return
            val view = PdfViewport(page,sheet.baseWidth,sheet.baseHeight,tr)
            val layers = pdf.layers(sheet.keys,view,width,height)
            paint.isAntiAlias = false
            paint.isFilterBitmap = true
            fun owned(d: Bounds) = Rect(d.l.roundToInt(),d.t.roundToInt(),d.r.roundToInt(),d.b.roundToInt())
            fun exclude(tiles: List<PdfImage>) {
                for ((key,_) in tiles) {
                    canvas.clipOutRect(owned(key.destination(view)))
                }
            }
            fun draw(tile: PdfImage) {
                val (key,image) = tile
                val d = key.destination(view)
                val src = Rect(key.padLeft,key.padTop,key.padLeft+key.contentWidth,key.padTop+key.contentHeight)
                // Map the content rectangle exactly, but let bilinear taps reach
                // the apron. Passing the narrow src to drawBitmap would clamp them.
                val sx = (d.r-d.l)/src.width()
                val sy = (d.b-d.t)/src.height()
                val padded = RectF(d.l-src.left*sx,d.t-src.top*sy,
                    d.r+(image.width-src.right)*sx,d.b+(image.height-src.bottom)*sy)
                val save = canvas.save()
                try {
                    if (canvas.clipRect(owned(d))) canvas.drawBitmap(image,null,padded,paint)
                } finally { canvas.restoreToCount(save) }
            }
            if (layers.base!=null || layers.previous.isNotEmpty()) {
                val coarse = canvas.save()
                try {
                    exclude(layers.target)
                    layers.base?.let {
                        val backdrop = canvas.save()
                        try {
                            exclude(layers.previous)
                            draw(it)
                        } finally { canvas.restoreToCount(backdrop) }
                    }
                    // Higher-priority retained pixels own their region, even if
                    // an interrupted pinch only completed one central block.
                    val last = layers.previous.lastOrNull()?.first
                    for (tile in layers.previous) {
                        draw(tile)
                        val key = tile.first
                        if (last!=null && (key.fullWidth!=last.fullWidth || key.fullHeight!=last.fullHeight))
                            canvas.clipOutRect(owned(key.destination(view)))
                    }
                } finally { canvas.restoreToCount(coarse) }
            }
            layers.target.forEach(::draw)
        } finally { canvas.restoreToCount(depth) }
    }

    override fun onDrawFrontBufferedLayer(canvas: Canvas,bufferWidth: Int,bufferHeight: Int,param: Segment) {
        guardRender({ failed("front", it) }) {
            val preview = param.preview as? Preview.Trace ?: return
            val plan = front.plan(param) ?: return
            page(canvas, bufferWidth, bufferHeight, param.transform, param.width, param.height,param.infinite,
                param.dark,param.dimClip) { dark ->
                val box = plan.dirty
                if (box.l >= box.r || box.t >= box.b) return
                canvas.withClip(box.l,box.t,box.r,box.b) {
                    drawColor(Color.TRANSPARENT,PorterDuff.Mode.CLEAR)
                    for (part in plan.parts)
                        drawInk(this,preview.style,shape(preview.style.pen,part),dark)
                }
            }
        }
    }

    private fun paper(canvas: Canvas,sheet: Sheet,visible: Bounds,dark: Boolean) {
        canvas.drawColor(if (dark) 0xff22282f.toInt() else 0xfffffefa.toInt())
        sheet.backgroundAssetName?.let { name ->
            sheet.images?.get(name)?.let {
                background.draw(canvas,sheet.width,sheet.height,it,sheet.backgroundMode,dark)
            }
            return
        }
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

    private fun frameMarks(canvas: Canvas,sheet: Sheet,dark: Boolean,showExcerpts: Boolean) {
        if (!sheet.margins.expanded && sheet.excerpts.isEmpty()) return
        val area = sheet.pdfRect
        val unit = sheet.density/sheet.transform.scale
        if (sheet.margins.expanded) {
            paint.reset()
            paint.style = Paint.Style.STROKE
            paint.color = if (dark) 0x527c9db3 else 0x48638194
            paint.strokeWidth = unit.coerceAtLeast(.2f)
            canvas.drawRect(area.l,area.t,area.r,area.b,paint)
        }
        if (!showExcerpts || sheet.excerpts.isEmpty()) return
        val depth = canvas.save()
        try {
            if (!canvas.clipRect(area.l,area.t,area.r,area.b)) return
            paint.reset()
            paint.isAntiAlias = true
            val dash = DashPathEffect(floatArrayOf(4f*unit,3f*unit),0f)
            for (entry in sheet.excerpts) {
                val box = area.excerptArea(entry.link.rect())
                paint.pathEffect = null
                paint.color = if (dark) 0x2637dcca else 0x1f13af96
                paint.style = Paint.Style.FILL
                canvas.drawRect(box.l,box.t,box.r,box.b,paint)
                paint.color = if (dark) 0xe087eadd.toInt() else 0xda067c73.toInt()
                paint.style = Paint.Style.STROKE
                paint.pathEffect = dash
                paint.strokeWidth = 1.25f*unit
                canvas.drawRect(box.l,box.t,box.r,box.b,paint)
            }
        } finally { canvas.restoreToCount(depth) }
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
            if (sheet.margins.expanded) {
                page(canvas,bufferWidth,bufferHeight,tr,sheet.width,sheet.height,false) {
                    val visible = Bounds.of(listOf(tr.world(Vec2(0f,0f)),tr.world(Vec2(bufferWidth.toFloat(),bufferHeight.toFloat()))))
                    paper(canvas,sheet.copy(template=sheet.margins.pattern,backgroundAssetName=null),visible,snapshot.dark)
                }
            }
            if (sheet.pdf != null) drawPdf(canvas,sheet,snapshot,bufferWidth,bufferHeight)
            page(canvas, bufferWidth, bufferHeight, tr, sheet.width, sheet.height,sheet.infinite,
                snapshot.darkInk(sheet),snapshot.dimClip(sheet)) { dark ->
                val visible = Bounds.of(listOf(tr.world(Vec2(0f,0f)),tr.world(Vec2(bufferWidth.toFloat(),bufferHeight.toFloat()))))
                if (sheet.pdf == null) {
                    if (!sheet.margins.expanded) paper(canvas,sheet,visible,snapshot.dark)
                    else {
                        val area = sheet.pdfRect
                        canvas.withClip(area.l,area.t,area.r,area.b) {
                            translate(area.l,area.t)
                            paper(canvas,sheet.copy(width=sheet.baseWidth,height=sheet.baseHeight),
                                visible.move(Vec2(-area.l,-area.t)),snapshot.dark)
                        }
                    }
                }
                frameMarks(canvas,sheet,dark,snapshot.showExcerpts)
                if (sheet.pane == null) {
                    paint.textSize = 22f
                    paint.color = Color.GRAY
                    canvas.drawText(if (sheet.damaged) "此页损坏，已保护原件" else "正在读取…",32f,64f,paint)
                } else {
                    for (s in sheet.pane.visible(visible)) {
                        if (s.id == sheet.hiddenId || s.id in sheet.hiddenIds) continue
                        element(canvas,s,dark,sheet.images,sheet.crop != null && s.id == sheet.selectedBox?.id)
                    }
                    if (sheet.pose == null) sheet.selected?.let { selection(canvas,it,tr.scale) }
                    sheet.selectedBox?.let { controls(canvas,it,tr.scale,sheet.crop) }
                }
            }
        }
        // Handles can extend beyond the paper or into a neighbouring page in a continuous strip.
        for (sheet in snapshot.sheets) sheet.pose?.let {
            turnControl(canvas,it,sheet.transform,sheet.density,bufferWidth,bufferHeight,false)
        }
    }
}

internal fun inkColor(color: Int,dark: Boolean): Int {
    if (!dark || Color.luminance(color) >= .38f) return color
    fun lift(v: Int) = 148 + v*107/255
    return Color.argb(Color.alpha(color),lift(Color.red(color)),lift(Color.green(color)),lift(Color.blue(color)))
}

/** Each drawing thread owns a painter. Never share mutable Paint or Path instances across views. */
internal open class PagePainter {
    protected val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    protected data class Shape(val path: Path,val fill: Boolean)
    private val paths = object : LruCache<String,Pair<StrokeElement,Shape>>(240000) {
        override fun sizeOf(key: String,value: Pair<StrokeElement,Shape>) = value.first.points.size + 24
    }
    fun clearPaths() = paths.evictAll()

    protected fun shape(pen: Preset,part: Brush.Part): Shape = when (val geometry = pen.path(part)) {
        is InkPath.Dot -> Shape(Path().apply {
            addCircle(geometry.center.x,geometry.center.y,geometry.radius,Path.Direction.CW)
        },true)
        is InkPath.Line -> Shape(line(geometry.vertices,geometry.closed),geometry.closed)
    }

    protected fun drawInk(canvas: Canvas,style: InkStyle,shape: Shape,dark: Boolean,committed: Boolean = false) {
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

    private fun stroke(canvas: Canvas,s: StrokeElement,dark: Boolean) {
        val pen = Preset(s.brushType,s.colorArgb,s.baseWidth)
        val geometry = paths.get(s.id)?.takeIf { it.first === s }?.second
            ?: shape(pen,Brush.part(s.points)).also { paths.put(s.id,s to it) }
        drawInk(canvas,InkStyle(pen,s.alpha),geometry,dark,committed=true)
    }

    protected fun element(canvas: Canvas,item: SceneElement,dark: Boolean,images: SceneImages?,uncropped: Boolean) {
        when (item) {
            is StrokeElement -> if (item.brushType != BrushType.LASER) stroke(canvas,item,dark)
            is BoxElement -> content(canvas,item,dark,images,uncropped)
        }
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
            is TextElement -> RichDrawing.text(canvas,item,inkColor(item.colorArgb,dark),dark)
            is TapeElement -> RichDrawing.tape(canvas,item)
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
        tr: ViewportTransform, width: Float, height: Float, infinite: Boolean,
        dark: Boolean = false, dimClip: Bounds? = null, draw: (Boolean) -> Unit) {
        if (bufferWidth <= 0 || bufferHeight <= 0 || width !in 1f..100000f || height !in 1f..100000f) return
        // Reject offscreen pages before passing large translations to Skia.
        if (!infinite && (tr.offset.x >= bufferWidth || tr.offset.y >= bufferHeight ||
            tr.offset.x + width * tr.scale <= 0f || tr.offset.y + height * tr.scale <= 0f)) return
        // DIM keeps the PDF light, but the surrounding paper is dark. Clip in device
        // space before any page or object transform. Each pixel is painted just once
        // even when a translucent marker straddles the edge or a selection rotates.
        repeat(if (dimClip == null) 1 else 2) { pass ->
            val depth = canvas.save()
            try {
                if (dimClip != null) {
                    val visible = with(dimClip) {
                        if (pass == 0) canvas.clipRect(l,t,r,b) else canvas.clipOutRect(l,t,r,b)
                    }
                    if (!visible) return@repeat
                }
                canvas.translate(tr.offset.x,tr.offset.y)
                canvas.scale(tr.scale,tr.scale)
                if (infinite || canvas.clipRect(0f,0f,width,height)) draw(dark || pass == 1)
            } finally { canvas.restoreToCount(depth) }
        }
    }

    fun drawPreview(canvas: Canvas,width: Int,height: Int,packet: Segment,trail: Path? = null) {
        page(canvas,width,height,packet.transform,packet.width,packet.height,packet.infinite,
            packet.dark,packet.dimClip) { dark ->
            when (val preview = packet.preview) {
                is Preview.Strip -> preview.element?.let { element(canvas,it,dark,packet.images,false) }
                is Preview.Object -> {
                    content(canvas,preview.element,dark,packet.images,preview.crop != null)
                    if (preview.editing) controls(canvas,preview.element,packet.transform.scale,preview.crop,preview.outline)
                }
                is Preview.Drag -> if (preview.pose == null) selection(canvas,preview.bounds,packet.transform.scale)
                is Preview.Rotate -> {
                    val pivot = preview.original.center
                    val saved = canvas.save()
                    try {
                        canvas.rotate(preview.pose.degrees-preview.original.degrees,pivot.x,pivot.y)
                        for (item in preview.elements) element(canvas,item,dark,packet.images,false)
                        (preview.elements.singleOrNull() as? BoxElement)?.let {
                            controls(canvas,it,packet.transform.scale,null)
                        }
                    } finally { canvas.restoreToCount(saved) }
                }
                is Preview.Trace -> {
                    // Only the lasso and eraser guides use a regular View path.
                    paint.reset()
                    paint.isAntiAlias = true
                    paint.style = Paint.Style.STROKE
                    paint.strokeCap = Paint.Cap.ROUND
                    paint.strokeJoin = Paint.Join.ROUND
                    paint.strokeWidth = preview.style.pen.width
                    paint.color = inkColor(preview.style.pen.color,dark)
                    paint.alpha = (Color.alpha(paint.color)*preview.style.alpha).roundToInt()
                    canvas.drawPath(checkNotNull(trail),paint)
                }
            }
        }
        val pose = when (val preview = packet.preview) {
            is Preview.Rotate -> preview.pose
            is Preview.Drag -> preview.pose
            else -> null
        }
        if (pose != null) turnControl(canvas,pose,packet.transform,packet.density,width,height,
            packet.preview is Preview.Rotate)
    }

    /** Draw controls in physical view coordinates so zoom changes neither size nor touch affordance. */
    protected fun turnControl(canvas: Canvas,pose: SelectionFrame,tr: ViewportTransform,density: Float,
                              width: Int,height: Int,bubble: Boolean) {
        val top = tr.screen(pose.handle(0f))
        val grip = tr.screen(pose.handle(TURN_GAP_DP*density/tr.scale))
        val blue = 0xff196dd0.toInt()
        paint.reset()
        paint.isAntiAlias = true
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.6f*density
        paint.color = blue
        canvas.drawPath(line(pose.corners.map(tr::screen),true),paint)
        canvas.drawLine(top.x,top.y,grip.x,grip.y,paint)
        paint.style = Paint.Style.FILL
        canvas.drawCircle(grip.x,grip.y,10f*density,paint)
        paint.color = Color.WHITE
        paint.style = Paint.Style.STROKE
        canvas.drawCircle(grip.x,grip.y,10f*density,paint)
        paint.strokeCap = Paint.Cap.ROUND
        val r = 4.6f*density
        canvas.drawArc(grip.x-r,grip.y-r,grip.x+r,grip.y+r,-23f,273f,false,paint)
        canvas.drawLine(grip.x-r*.36f,grip.y-r,grip.x-r,grip.y-r,paint)
        canvas.drawLine(grip.x-r*.36f,grip.y-r,grip.x-r*.35f,grip.y-r*.35f,paint)
        if (!bubble) return
        val label = "${pose.degrees.roundToInt()%360}°"
        paint.style = Paint.Style.FILL
        paint.textSize = 15f*density
        paint.isFakeBoldText = true
        paint.textAlign = Paint.Align.CENTER
        val half = paint.measureText(label)*.5f+10f*density
        val h = 15f*density
        val gap = 18f*density+half
        val preferred = if (grip.x+gap+half < width) grip.x+gap else grip.x-gap
        val x = preferred.coerceIn(half,max(half,width-half))
        val y = grip.y.coerceIn(h,max(h,height-h))
        paint.color = if (pose.degrees%45f == 0f) blue else 0xff26394d.toInt()
        canvas.drawRoundRect(x-half,y-h,x+half,y+h,h,h,paint)
        paint.color = Color.WHITE
        canvas.drawText(label,x,y-(paint.ascent()+paint.descent())*.5f,paint)
    }
}
