package com.inkslate.notes

import android.graphics.*
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.rendering.PDFRenderer
import com.inkslate.pdf.PdfTiles
import kotlinx.coroutines.runBlocking
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers

/** Inspect the one renderer already owned by this test document. No shared test backend. */
internal fun PdfTiles.software(): SoftwarePdf {
    runBlocking { thumbnail(0, 48, 68) }
    return Shadow.extract(ReflectionHelpers.getField<PdfRenderer>(this, "renderer"))
}

internal fun PdfTiles.cached(name: String): Long =
    ReflectionHelpers.getField(ReflectionHelpers.getField<Any>(this, name), "used")

/** API 33 Robolectric lacks PDFium. Replace just the page backend with software PDFBox. */
@Implements(PdfRenderer::class)
class SoftwarePdf {
    private lateinit var document: PDDocument
    private var open = false
    var openings = 0
        private set
    @Volatile var beforeRender: ((Int, Bitmap, Matrix) -> Unit)? = null
    @Volatile var closed = false
        private set

    @Implementation fun __constructor__(fd: ParcelFileDescriptor) {
        document = ParcelFileDescriptor.AutoCloseInputStream(fd).use { PDDocument.load(it) }
    }

    @Implementation fun getPageCount() = document.numberOfPages

    @Implementation fun openPage(index: Int): PdfRenderer.Page {
        check(!open)
        open = true
        openings++
        val page = Shadow.newInstanceOf(PdfRenderer.Page::class.java)
        Shadow.extract<SoftwarePage>(page).apply {
            pdf = document
            number = index
            owner = this@SoftwarePdf
            release = { check(open); open = false }
        }
        return page
    }

    @Implementation fun close() {
        check(!open)
        document.close()
        closed = true
    }
}

@Implements(PdfRenderer.Page::class)
class SoftwarePage {
    lateinit var pdf: PDDocument
    lateinit var owner: SoftwarePdf
    lateinit var release: () -> Unit
    var number = 0

    @Implementation fun getWidth() = pdf.getPage(number).cropBox.width.toInt()
    @Implementation fun getHeight() = pdf.getPage(number).cropBox.height.toInt()
    @Implementation fun close() = release()

    @Implementation fun render(bitmap: Bitmap, clip: Rect, matrix: Matrix, mode: Int) {
        check(mode == PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        check(bitmap.config == Bitmap.Config.ARGB_8888)
        check(clip.left == 0 && clip.top == 0 && clip.right in 1..bitmap.width && clip.bottom in 1..bitmap.height)
        owner.beforeRender?.invoke(number, bitmap, matrix)
        val canvas = Canvas(bitmap)
        canvas.clipRect(clip)
        canvas.concat(matrix)
        PDFRenderer(pdf).renderPageToGraphics(number, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }, canvas)
    }
}
