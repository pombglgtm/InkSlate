package com.inkslate.pdf

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.icu.text.BreakIterator
import com.inkslate.canvas.*
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.documentinterchange.markedcontent.PDPropertyList
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.util.Matrix
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.*

/** All positions go through the same crop and rotation transform as ink. */
internal class RichVector(
    private val document: PDDocument, private val stream: PDPageContentStream, private val page: PdfBox
) {
    private fun line(points: List<Vec2>) = with(stream) {
        page.pdf(points.first()).let { moveTo(it.x,it.y) }
        points.drop(1).forEach { p -> page.pdf(p).let { lineTo(it.x,it.y) } }
    }

    private fun place(element: BoxElement,rect: Bounds,image: PDImageXObject) {
        val (topLeft,_,bottomRight,bottomLeft) = rect.corners.map { page.pdf(element.toWorld(it)) }
        val x = bottomRight-bottomLeft
        val y = topLeft-bottomLeft
        stream.drawImage(image,Matrix(x.x,x.y,y.x,y.y,bottomLeft.x,bottomLeft.y))
    }

    fun image(item: ImageElement,image: PDImageXObject) = with(stream) {
        saveGraphicsState()
        line(item.outline)
        closePath()
        clipEvenOdd()
        place(item,item.frame,image)
        restoreGraphicsState()
    }

    /** Opaque vector overlay. Preserve the original PDF text and content streams. */
    fun tape(item: TapeElement) = with(stream) {
        val outline = item.handles()
        line(outline)
        closePath()
        fill()
        if (item.style == TapeStyle.STRIPED) {
            line(outline)
            closePath()
            clip()
            val c = item.stripeColor
            setStrokingColor((c shr 16 and 255)/255f,(c shr 8 and 255)/255f,(c and 255)/255f)
            setLineWidth(item.pitch*.23f)
            item.stripes { a,b -> line(listOf(item.toWorld(a),item.toWorld(b))) }
            stroke()
        }
    }

    fun band(label: TextElement) = with(stream) {
        line(label.frame.corners.map(label::toWorld))
        closePath()
        fill()
    }

    fun border(item: TextElement) = with(stream) {
        line(item.borderBox.corners.map(item::toWorld))
        closePath()
        setLineWidth(item.borderWidth)
        stroke()
    }

    suspend fun text(item: TextElement) = with(stream) {
        line(item.frame.corners.map(item::toWorld))
        closePath()
        clip()
        val layout = RichLayout(item)
        for (m in layout.markers) {
            if (m.checked == null) {
                val center = m.box.center
                line(List(16) { i ->
                    val a = i*PI/8
                    item.toWorld(center+Vec2(cos(a).toFloat(),sin(a).toFloat())*(m.box.width*.18f))
                })
                closePath()
                fill()
            } else {
                setLineWidth(m.weight)
                line(m.box.corners.map(item::toWorld))
                closePath()
                stroke()
                if (m.checked) { line(m.tick.map(item::toWorld)); stroke() }
            }
        }
        for (run in layout.runs) {
            currentCoroutineContext().ensureActive()
            if (run.value.isBlank()) continue
            // System fallback fonts shape Unicode exactly as on the canvas. No
            // Type 1 encoding, font downloads, or whole-page rasterization.
            beginMarkedContent(COSName.getPDFName("Span"),PDPropertyList.create(COSDictionary().apply {
                setString(COSName.ACTUAL_TEXT,run.value)
            }))
            glyphs(item,run)
            endMarkedContent()
        }
    }

    // A color emoji can have no outline. Keep its modifiers and ZWJ sequence
    // together but never rasterize the surrounding text in the same Markdown run.
    private suspend fun glyphs(item: TextElement,run: GlyphRun) {
        val text = run.value
        fun hasColorGlyph(value: String) = value.codePoints().anyMatch {
            it in 0x1f000..0x1faff || it == 0xfe0f || it in 0x2600..0x27bf
        }
        if (!hasColorGlyph(text)) return outline(item,run)
        val breaks = BreakIterator.getCharacterInstance().apply { setText(text) }
        var start = breaks.first()
        var vectorStart = start
        var x = run.x
        fun emit(end: Int,color: Boolean) {
            if (end <= vectorStart) return
            val range = run.copy(value=text.substring(vectorStart,end),x=x)
            if (color) colorRun(item,range) else outline(item,range)
            x += run.paint.measureText(text,vectorStart,end)
            vectorStart = end
        }
        while (start < text.length) {
            val end = breaks.next()
            if (hasColorGlyph(text.substring(start,end))) {
                currentCoroutineContext().ensureActive()
                emit(start,false)
                emit(end,true)
            }
            start = end
        }
        emit(text.length,false)
    }

    private fun outline(item: TextElement,run: GlyphRun) {
        if (run.value.isBlank()) return
        val path = Path()
        run.paint.getTextPath(run.value,0,run.value.length,run.x,run.baseline,path)
        if (path.isEmpty) return colorRun(item,run)
        // A move in Path.approximate starts a contour at the preceding length
        // fraction. Preserve counter contours with non-zero winding.
        val points = path.approximate((run.paint.textSize*.001f).coerceIn(.002f,.12f))
        for (i in points.indices step 3) {
            val p = page.pdf(item.toWorld(Vec2(points[i+1],points[i+2])))
            if (i == 0 || points[i] == points[i-3]) stream.moveTo(p.x,p.y) else stream.lineTo(p.x,p.y)
        }
        stream.fill()
    }

    private fun colorRun(element: TextElement,run: GlyphRun) {
        val pad = run.paint.textSize*.25f
        val w = run.paint.measureText(run.value)+pad*2
        val h = run.paint.textSize*1.75f
        val scale = min(4f,2048f/max(w,h))
        val bitmap = Bitmap.createBitmap(max(1,ceil(w*scale).toInt()),max(1,ceil(h*scale).toInt()),
            Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply {
            scale(scale,scale)
            // The enclosing PDF graphics state already applies the text alpha.
            drawText(run.value,pad,run.paint.textSize*1.25f,Paint(run.paint).apply { alpha=255 })
        }
        val x = run.x-pad
        val y = run.baseline-run.paint.textSize*1.25f
        place(element,Bounds(x,y,x+w,y+h),LosslessFactory.createFromImage(document,bitmap))
    }
}
