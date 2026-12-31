package com.inkslate.pdf

import android.graphics.Bitmap
import com.inkslate.canvas.*
import com.tom_roush.pdfbox.cos.*
import com.tom_roush.pdfbox.pdmodel.*
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream.AppendMode
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState
import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.ceil

/** Export policy is request-local. Apply before computing infinite canvas bounds.
 * The editor, shelf, clipboard and backup always see the unmodified scene. */
fun PageScene.forExport(keepTape: Boolean): PageScene {
    if (tapes.isEmpty()) return this
    if (!keepTape) return copy(elements=elements.filterNot { it is TapeElement })
    if (tapes.none { it.revealed }) return this
    return copy(elements=elements.map { if (it is TapeElement && it.revealed) it.copy(revealed=false) else it })
}

internal fun PlannedPage.checkScene(scene: PageScene) {
    require(pageId == scene.pageId && totalW == scene.width && totalH == scene.height)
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
        for (key in listOf(COSName.EXT_G_STATE,COSName.XOBJECT,COSName.PROPERTIES)) {
            (resources.getDictionaryObject(key) as? COSDictionary)?.let {
                resources.setItem(key, COSDictionary(it))
            }
        }
        return PDPage(dict).also {
            it.mediaBox = original.mediaBox
            it.cropBox = original.cropBox
            it.rotation = original.rotation
            it.resources = PDResources(resources)
        }
    }

    private fun PDPageContentStream.rectangle(box: PdfBox) =
        addRect(box.left,box.bottom,box.right-box.left,box.top-box.bottom)

    /** Keep original streams byte-for-byte. APPEND(resetContext=true) wraps the old
     * streams (including this source clip) in q/Q. Never reveal content outside the
     * original CropBox merely by widening the page dictionaries. */
    private fun expand(output: PDDocument,page: PDPage,original: PdfBox,box: PdfBox) {
        val media = page.mediaBox
        page.mediaBox = PDRectangle().apply {
            lowerLeftX = media.lowerLeftX + (box.left-original.left)
            lowerLeftY = media.lowerLeftY + (box.bottom-original.bottom)
            upperRightX = media.upperRightX + (box.right-original.right)
            upperRightY = media.upperRightY + (box.top-original.top)
        }
        page.cropBox = PDRectangle().apply {
            lowerLeftX=box.left; lowerLeftY=box.bottom
            upperRightX=box.right; upperRightY=box.top
        }
        PDPageContentStream(output,page,AppendMode.PREPEND,true,false).use {
            it.rectangle(original)
            it.clip()
        }
    }

    suspend fun write(
        source: File?, plan: DocumentPagePlan, target: File,
        scene: suspend (PlannedPage) -> PageScene,
        loadImage: (String) -> Bitmap = { error("缺少图片资源") },
        keepTape: Boolean = false,
        originalOnly: Boolean = false,
        progress: (Int) -> Unit = {}
    ) {
        require(source == null || source.canonicalFile != target.canonicalFile)
        source?.let { PDDocument.load(it, memory()) }.use { input ->
            PDDocument(memory()).use { output ->
                output.version = maxOf(1.7f, input?.version ?: 0f)
                val assets = mutableMapOf<String,PDImageXObject>()
                fun image(name: String) = assets.getOrPut(name) {
                    LosslessFactory.createFromImage(output,loadImage(name))
                }
                plan.pages.forEachIndexed { i, p ->
                    currentCoroutineContext().ensureActive()
                    val page = p.sourcePdfPageIndex?.let { retain(requireNotNull(input).getPage(it)) }
                        ?: PDPage(PDRectangle(p.width, p.height))
                    output.addPage(page)
                    val original = page.box()
                    require(original.width == p.width && original.height == p.height)
                    // Even in crop-only mode annotation positions belong to the expanded
                    // coordinate system. Leave both original dictionaries untouched then.
                    val cropOnly = originalOnly && p.sourcePdfPageIndex != null
                    val box = original.expanded(p.margins)
                    if (p.margins.expanded && !cropOnly) {
                        if (p.sourcePdfPageIndex == null) {
                            page.mediaBox = PDRectangle(box.left,box.bottom,p.totalW,p.totalH)
                            page.cropBox = page.mediaBox
                        } else expand(output,page,original,box)
                    }
                    val current = scene(p).forExport(keepTape)
                    p.checkScene(current)
                    val elements = current.renderList()
                    if (elements.isNotEmpty() || p.sourcePdfPageIndex == null || p.margins.expanded && !cropOnly) {
                        PDPageContentStream(output, page, AppendMode.APPEND, true, true).use { stream ->
                            val layer = VectorLayer(stream, box)
                            if (p.margins.expanded) {
                                if (cropOnly) {
                                    stream.rectangle(original)
                                    stream.clip()
                                } else layer.margins(p,original)
                            }
                            if (p.sourcePdfPageIndex == null)
                                VectorLayer(stream,original).paper(p,p.backgroundAssetName?.let(::image))
                            val rich = RichVector(output,stream,box)
                            for (s in elements) {
                                currentCoroutineContext().ensureActive()
                                when (s) {
                                    is StrokeElement -> layer.stroke(s)
                                    is ShapeElement -> layer.shape(s)
                                    is TapeElement -> {
                                        layer.begin(s.colorArgb,1f)
                                        rich.tape(s)
                                        stream.restoreGraphicsState()
                                    }
                                    is TextElement -> {
                                        s.fill.color()?.let {
                                            layer.begin(it,1f)
                                            rich.band(s)
                                            stream.restoreGraphicsState()
                                        }
                                        layer.begin(s.colorArgb,1f)
                                        rich.text(s)
                                        stream.restoreGraphicsState()
                                        if (s.border && s.borderWidth > 0f) {
                                            layer.begin(CARD_EDGE,1f)
                                            rich.border(s)
                                            stream.restoreGraphicsState()
                                        }
                                    }
                                    is ImageElement -> rich.image(s,image(s.assetName))
                                    is ExcerptCardElement -> if (s.assetName.isNotEmpty()) {
                                        val (photo,label) = s.parts()
                                        rich.image(photo,image(s.assetName))
                                        layer.begin(CARD_BAND,1f)
                                        rich.band(label)
                                        stream.restoreGraphicsState()
                                        layer.begin(label.colorArgb,1f)
                                        rich.text(label)
                                        stream.restoreGraphicsState()
                                    }
                                }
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

    fun margins(page: PlannedPage,original: PdfBox) = with(stream) {
        saveGraphicsState()
        addRect(box.left,box.bottom,box.right-box.left,box.top-box.bottom)
        addRect(original.left,original.bottom,original.right-original.left,original.top-original.bottom)
        clipEvenOdd()
        color(0xfffffefa.toInt())
        addRect(box.left,box.bottom,box.right-box.left,box.top-box.bottom)
        fill()
        pattern(page.marginPaper())
        color(0xffc4cdd2.toInt())
        setLineWidth(.8f)
        addRect(original.left,original.bottom,original.right-original.left,original.top-original.bottom)
        stroke()
        restoreGraphicsState()
    }

    fun paper(page: PlannedPage,image: PDImageXObject?) = with(stream) {
        color(0xfffffefa.toInt())
        addRect(0f, 0f, page.width, page.height)
        fill()
        if (image != null) {
            val r = paperRect(page.width,page.height,image.width,image.height,page.backgroundMode)
            saveGraphicsState()
            addRect(0f,0f,page.width,page.height)
            clip()
            drawImage(image,r.left,page.height-r.bottom,r.width(),r.height())
            restoreGraphicsState()
            return@with
        }
        pattern(page)
    }

    private fun pattern(page: PlannedPage) = with(stream) {
        setLineWidth(1f)
        color(0xffdce4e7.toInt())
        page.pattern({ x, y, a, b, red ->
            if (red) color(0xffbd7980.toInt())
            path(listOf(Vec2(x, y), Vec2(a, b)), false)
        }, { x, y -> circle(Vec2(x, y), 1.7f) })
    }

    fun begin(argb: Int,opacity: Float,highlight: Boolean = false) = with(stream) {
        val alpha = (argb ushr 24) / 255f * opacity
        val state = states.getOrPut(alpha to highlight) {
            PDExtendedGraphicsState().apply {
                strokingAlphaConstant = alpha
                nonStrokingAlphaConstant = alpha
                if (highlight) cosObject.setItem(COSName.BM, COSName.MULTIPLY)
            }
        }
        saveGraphicsState()
        setGraphicsStateParameters(state)
        color(argb)
    }

    fun shape(s: ShapeElement) = with(stream) {
        begin(s.colorArgb,s.alpha)
        setLineWidth(s.lineWidth)
        setLineCapStyle(1)
        setLineJoinStyle(1)
        if (s.brushType == BrushType.DASHED) setLineDashPattern(dashPattern(s.lineWidth),0f)
        for (segment in s.figure.paths()) path(segment,false)
        restoreGraphicsState()
    }

    fun stroke(s: StrokeElement) = with(stream) {
        val highlight = s.brushType == BrushType.HIGHLIGHTER
        begin(s.colorArgb,s.alpha,highlight)
        val first = s.points.first()
        when {
            s.points.all { it.x == first.x && it.y == first.y } ->
                circle(first.pos, Brush.width(s, first) / 2)
            s.brushType == BrushType.FOUNTAIN_PEN -> path(Brush.ribbon(s), true)
            else -> {
                setLineCapStyle(if (highlight) 0 else 1)
                setLineJoinStyle(1)
                setLineWidth(s.baseWidth)
                if (s.brushType == BrushType.DASHED) setLineDashPattern(dashPattern(s.baseWidth),0f)
                path(Brush.smooth(s.points).map { it.pos }, false)
            }
        }
        restoreGraphicsState()
    }
}
