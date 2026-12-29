package com.inkslate.pdf

import com.inkslate.canvas.*
import com.tom_roush.pdfbox.cos.*
import com.tom_roush.pdfbox.pdmodel.*
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream.AppendMode
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState
import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.ceil

internal fun PageScene.ink() = elements.filterIsInstance<StrokeElement>()
    .sortedWith(compareBy({ it.brushType != BrushType.HIGHLIGHTER }, { it.zIndex }))

internal fun PlannedPage.checkScene(scene: PageScene) {
    require(pageId == scene.pageId && width == scene.width && height == scene.height)
}

internal inline fun PlannedPage.pattern(
    line: (Float, Float, Float, Float, Boolean) -> Unit,
    dot: (Float, Float) -> Unit
) {
    if (template == PageTemplate.BLANK) return
    val columns = 1 until ceil(width / 32).toInt()
    val rows = 1 until ceil(height / 32).toInt()
    if (template == PageTemplate.DOTTED) {
        if (columns.last.toLong() * rows.last > 500000) throw PdfException(PdfFailure.LIMIT)
        for (x in columns) for (y in rows) dot(x * 32f, y * 32f)
        return
    }
    val cornell = template == PageTemplate.CORNELL
    val bottom = if (cornell) height * .8f else height
    for (y in rows) if (y * 32f <= bottom) line(0f, y * 32f, width, y * 32f, false)
    if (template == PageTemplate.GRID) for (x in columns) line(x * 32f, 0f, x * 32f, height, false)
    if (cornell) {
        line(width * .27f, 0f, width * .27f, bottom, true)
        line(0f, bottom, width, bottom, true)
    }
}

object VectorExport {
    /** Source stays open through save. Copy page dictionaries, retain the original encoded
     * streams and materialize inherited entries before attaching to the new page tree. */
    private fun retain(original: PDPage): PDPage {
        val dict = COSDictionary(original.cosObject)
        dict.removeItem(COSName.PARENT)
        val contents = dict.getDictionaryObject(COSName.CONTENTS)
        if (contents is COSArray) dict.setItem(COSName.CONTENTS, COSArray().apply { addAll(contents) })
        val resources = original.resources?.let { COSDictionary(it.cosObject) } ?: COSDictionary()
        (resources.getDictionaryObject(COSName.EXT_G_STATE) as? COSDictionary)?.let {
            resources.setItem(COSName.EXT_G_STATE, COSDictionary(it))
        }
        return PDPage(dict).also {
            it.mediaBox = original.mediaBox
            it.cropBox = original.cropBox
            it.rotation = original.rotation
            it.resources = PDResources(resources)
        }
    }

    suspend fun write(
        source: File?, plan: DocumentPagePlan, target: File,
        scene: suspend (PlannedPage) -> PageScene,
        progress: (Int) -> Unit = {}
    ) {
        require(source == null || source.canonicalFile != target.canonicalFile)
        source?.let { PDDocument.load(it, memory()) }.use { input ->
            PDDocument(memory()).use { output ->
                output.version = maxOf(1.7f, input?.version ?: 0f)
                plan.pages.forEachIndexed { i, p ->
                    currentCoroutineContext().ensureActive()
                    val page = p.sourcePdfPageIndex?.let { retain(requireNotNull(input).getPage(it)) }
                        ?: PDPage(PDRectangle(p.width, p.height))
                    output.addPage(page)
                    val box = page.box()
                    require(box.width == p.width && box.height == p.height)
                    val current = scene(p)
                    p.checkScene(current)
                    val strokes = current.ink()
                    if (strokes.isNotEmpty() || p.sourcePdfPageIndex == null) {
                        PDPageContentStream(output, page, AppendMode.APPEND, true, true).use { stream ->
                            val layer = VectorLayer(stream, box)
                            if (p.sourcePdfPageIndex == null) layer.paper(p)
                            for (s in strokes) {
                                currentCoroutineContext().ensureActive()
                                layer.stroke(s)
                            }
                        }
                    }
                    progress(i + 1)
                }
                currentCoroutineContext().ensureActive()
                output.save(target)
            }
        }
    }
}

private class VectorLayer(private val stream: PDPageContentStream, private val box: PdfBox) {
    private val states = mutableMapOf<Pair<Float, Boolean>, PDExtendedGraphicsState>()

    private fun path(points: List<Vec2>, fill: Boolean) = with(stream) {
        box.pdf(points.first()).let { moveTo(it.x, it.y) }
        for (i in 1..points.lastIndex) box.pdf(points[i]).let { lineTo(it.x, it.y) }
        if (fill) {
            closePath()
            fill()
        } else stroke()
    }

    private fun circle(center: Vec2, r: Float) = with(stream) {
        val (x, y) = box.pdf(center)
        val k = .55228475f * r
        moveTo(x + r, y)
        curveTo(x+r,y+k, x+k,y+r, x,y+r)
        curveTo(x-k,y+r, x-r,y+k, x-r,y)
        curveTo(x-r,y-k, x-k,y-r, x,y-r)
        curveTo(x+k,y-r, x+r,y-k, x+r,y)
        closePath()
        fill()
    }

    private fun color(argb: Int) = with(stream) {
        val r = (argb shr 16 and 255) / 255f
        val g = (argb shr 8 and 255) / 255f
        val b = (argb and 255) / 255f
        setStrokingColor(r, g, b)
        setNonStrokingColor(r, g, b)
    }

    fun paper(page: PlannedPage) = with(stream) {
        color(0xfffffefa.toInt())
        addRect(0f, 0f, page.width, page.height)
        fill()
        setLineWidth(1f)
        color(0xffdce4e7.toInt())
        page.pattern({ x, y, a, b, red ->
            if (red) color(0xffbd7980.toInt())
            path(listOf(Vec2(x, y), Vec2(a, b)), false)
        }, { x, y -> circle(Vec2(x, y), 1.7f) })
    }

    fun stroke(s: StrokeElement) = with(stream) {
        val highlight = s.brushType == BrushType.HIGHLIGHTER
        val alpha = (s.colorArgb ushr 24) / 255f * s.alpha
        val state = states.getOrPut(alpha to highlight) {
            PDExtendedGraphicsState().apply {
                strokingAlphaConstant = alpha
                nonStrokingAlphaConstant = alpha
                if (highlight) cosObject.setItem(COSName.BM, COSName.MULTIPLY)
            }
        }
        saveGraphicsState()
        setGraphicsStateParameters(state)
        color(s.colorArgb)
        val first = s.points.first()
        when {
            s.points.all { it.x == first.x && it.y == first.y } ->
                circle(first.pos, Brush.width(s, first) / 2)
            s.brushType == BrushType.FOUNTAIN_PEN -> path(Brush.ribbon(s), true)
            else -> {
                setLineCapStyle(if (highlight) 0 else 1)
                setLineJoinStyle(1)
                setLineWidth(s.baseWidth)
                path(Brush.smooth(s.points).map { it.pos }, false)
            }
        }
        restoreGraphicsState()
    }
}
