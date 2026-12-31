package com.inkslate.pdf

import android.graphics.*
import com.inkslate.canvas.*
import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.*

internal data class PngSize(val width: Int, val height: Int, val heights: List<Int>)

internal fun pngSize(pages: List<PlannedPage>, budget: Long): PngSize {
    require(pages.isNotEmpty())
    // Reserve a reusable tile and room for compression buffers before allocating the image.
    val pixels = (min(64 * MB, budget) - 5 * MB) / 4
    val ratios = pages.map { it.totalH.toDouble() / it.totalW }
    val sum = ratios.sum()
    val width = minOf(if (pages.size == 1) 3072 else 2048,
        sqrt(pixels.coerceAtLeast(0) / sum).toInt(),
        ((32768 - pages.size) / sum).toInt())
    require(width >= 360) { "长图过大，请分批导出或选择当前页" }
    val heights = ratios.map { max(1, (it * width).toInt()) }
    val height = heights.sumOf { it.toLong() }
    require(height in 1..32768 && width * height <= pixels) { "图像超过内存上限，请分批导出" }
    return PngSize(width, height.toInt(), heights)
}

/** Round shared edges once, so the PDF renderer sees only the inset page's own pixels. */
private fun PlannedPage.pixels(w: Int,h: Int): Rect {
    val rect = pdfRect
    val left = (rect.l / totalW * w).roundToInt().coerceIn(0,w-1)
    val top = (rect.t / totalH * h).roundToInt().coerceIn(0,h-1)
    return Rect(left,top,(rect.r / totalW * w).roundToInt().coerceIn(left+1,w),
        (rect.b / totalH * h).roundToInt().coerceIn(top+1,h))
}

private fun drawPaper(canvas: Canvas,page: PlannedPage,loadImage: (String) -> Bitmap?) {
    canvas.drawColor(0xfffffefa.toInt())
    val asset = page.backgroundAssetName
    if (asset != null) {
        val paper = checkNotNull(loadImage(asset)) { "缺少纸张底图" }
        PaperDrawing().draw(canvas,page.width,page.height,paper,page.backgroundMode)
    } else {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xffdce4e7.toInt(); strokeWidth = 1f }
        page.pattern({ x,y,a,b,red ->
            if (red) paint.color = 0xffbd7980.toInt()
            canvas.drawLine(x,y,a,b,paint)
        }, { x,y -> canvas.drawCircle(x,y,1.7f,paint) })
    }
}

private suspend fun drawAnnotations(canvas: Canvas, page: PlannedPage, scene: PageScene, width: Int, height: Int,
                                    loadImage: (String) -> Bitmap?) {
    page.checkScene(scene)
    canvas.save()
    canvas.clipRect(0, 0, width, height)
    canvas.scale(width / page.totalW, height / page.totalH)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    val rect = page.pdfRect
    if (page.margins.expanded) {
        canvas.save()
        canvas.clipOutRect(rect.l,rect.t,rect.r,rect.b)
        drawPaper(canvas,page.marginPaper(),loadImage)
        val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xffc4cdd2.toInt()
            strokeWidth = .8f
            style = Paint.Style.STROKE
        }
        canvas.drawRect(rect.l,rect.t,rect.r,rect.b,edge)
        canvas.restore()
    }
    if (page.sourcePdfPageIndex == null) {
        canvas.save()
        canvas.clipRect(rect.l,rect.t,rect.r,rect.b)
        canvas.translate(rect.l,rect.t)
        drawPaper(canvas,page,loadImage)
        canvas.restore()
    }
    for (s in scene.renderList()) {
        currentCoroutineContext().ensureActive()
        when (s) {
            is TextElement -> { RichDrawing.text(canvas,s); continue }
            is TapeElement -> { RichDrawing.tape(canvas,s); continue }
            is ShapeElement -> { RichDrawing.shape(canvas,s); continue }
            is ImageElement -> { RichDrawing.image(canvas,s,loadImage(s.assetName)); continue }
            is ExcerptCardElement -> {
                RichDrawing.card(canvas,s,if (s.assetName.isEmpty()) null else loadImage(s.assetName))
                continue
            }
            is StrokeElement -> Unit
        }
        val highlight = s.brushType == BrushType.HIGHLIGHTER
        paint.color = s.colorArgb
        paint.alpha = (Color.alpha(s.colorArgb) * s.alpha).roundToInt()
        paint.blendMode = if (highlight) BlendMode.MULTIPLY else BlendMode.SRC_OVER
        paint.strokeWidth = s.baseWidth
        paint.pathEffect = if (s.brushType == BrushType.DASHED) DashPathEffect(dashPattern(s.baseWidth),0f) else null
        paint.strokeCap = if (highlight) Paint.Cap.BUTT else Paint.Cap.ROUND
        paint.strokeJoin = Paint.Join.ROUND
        val first = s.points.first()
        paint.style = Paint.Style.FILL
        if (s.points.all { it.pos == first.pos }) {
            canvas.drawCircle(first.x, first.y, Brush.width(s, first) / 2, paint)
        } else {
            val ribbon = s.brushType == BrushType.FOUNTAIN_PEN
            val points = if (ribbon) Brush.ribbon(s) else Brush.smooth(s.points).map { it.pos }
            val path = Path()
            path.moveTo(points.first().x, points.first().y)
            for (i in 1..points.lastIndex) path.lineTo(points[i].x, points[i].y)
            if (ribbon) path.close() else paint.style = Paint.Style.STROKE
            canvas.drawPath(path, paint)
        }
    }
    canvas.restore()
}

suspend fun thumbnail(page: PlannedPage, scene: PageScene, pdf: PdfTiles?, source: File? = null,
                      loadImage: (String) -> Bitmap? = { null }): Bitmap {
    val scale = 256f / max(page.totalW, page.totalH)
    val w = max(1, (page.totalW * scale).roundToInt())
    val h = max(1, (page.totalH * scale).roundToInt())
    val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(result)
    page.sourcePdfPageIndex?.let { index ->
        val rect = page.pixels(w,h)
        val x = rect.width()
        val y = rect.height()
        val pageImage = if (pdf != null) pdf.thumbnail(index,x,y)
        // A shelf thumbnail is a one-shot render. Close the page and descriptor
        // before releasing the background slot. Never open an editor or start indexing.
        else openRenderer(requireNotNull(source)).use { reader ->
            val image = if (!page.margins.expanded) result else Bitmap.createBitmap(x,y,Bitmap.Config.ARGB_8888)
            reader.openPage(index).use { it.renderRegion(image,x,y) }
            image
        }
        if (pageImage !== result) canvas.drawBitmap(pageImage,null,rect,null)
    }
    drawAnnotations(canvas, page, scene, w, h, loadImage)
    return result
}

object PngExport {
    suspend fun write(
        source: File?, plan: DocumentPagePlan, target: File,
        scene: suspend (PlannedPage) -> PageScene,
        loadImage: (String) -> Bitmap = { error("缺少图片资源") },
        keepTape: Boolean = false, progress: (Int) -> Unit = {}
    ) {
        require(source == null || source.canonicalFile != target.canonicalFile)
        val size = pngSize(plan.pages, Runtime.getRuntime().maxMemory() / 5)
        val output = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
        var tile: Bitmap? = null
        try {
            val canvas = Canvas(output)
            source?.let(::openRenderer).use { pdf ->
                plan.pages.forEachIndexed { i, page ->
                    currentCoroutineContext().ensureActive()
                    val height = size.heights[i]
                    page.sourcePdfPageIndex?.let { index ->
                        val buffer = tile ?: Bitmap.createBitmap(TILE, TILE, Bitmap.Config.ARGB_8888)
                            .also { tile = it }
                        requireNotNull(pdf).openPage(index).use { original ->
                            val rect = page.pixels(size.width,height)
                            for (y in 0 until rect.height() step TILE) for (x in 0 until rect.width() step TILE) {
                                currentCoroutineContext().ensureActive()
                                original.renderRegion(buffer, rect.width(), rect.height(), x, y)
                                val area = Rect(0, 0, min(TILE, rect.width() - x), min(TILE, rect.height() - y))
                                val dest = Rect(area).apply { offset(rect.left+x,rect.top+y) }
                                canvas.drawBitmap(buffer, area, dest, null)
                            }
                        }
                    }
                    drawAnnotations(canvas, page, scene(page).forExport(keepTape), size.width, height, loadImage)
                    canvas.translate(0f, height.toFloat())
                    progress(i + 1)
                }
            }
            currentCoroutineContext().ensureActive()
            target.outputStream().use { check(output.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            // Software-only scratch images never handed to a view or the shared caches.
            tile?.recycle()
            output.recycle()
        }
    }
}
