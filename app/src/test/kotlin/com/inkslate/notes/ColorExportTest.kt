package com.inkslate.notes

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import com.inkslate.canvas.*
import com.inkslate.pdf.*
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = InkApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ColorExportTest {
    private val pane = DocumentPaneSession("test", PageScene("page", 384f, 144f))
    private val inks = listOf("#082B58", "#A14274", "#93D733").map { requireNotNull(parseRgb(it)) }

    private fun stroke(brush: BrushType, index: Int) {
        val y = 24f + 48f * index
        pane.tools = PenBox(preset = Preset(brush, -1, 12f)).withInkColor(inks[index])
        val input = InkGesture(pane, Tool.INK, Vec2(48f, y), 1f, 1f)
        input.append(StrokePoint(48f, y, 1f, 0f, 0f, 500))
        input.append(StrokePoint(320f, y, 1f, 0f, 0f, 600))
        assertTrue(input.finish())
    }

    @Test fun customInksSurviveLassoUndoDarkDisplayCborAndVectorAndPngExport() = runBlocking {
        stroke(BrushType.FOUNTAIN_PEN, 0)
        stroke(BrushType.BALLPOINT, 1)
        stroke(BrushType.HIGHLIGHTER, 2)
        pane.tools = pane.tools.copy(tool = Tool.LASSO)
        pane.lasso(Bounds(10f, 50f, 360f, 93f).corners)
        assertEquals(1, pane.selected.size)
        assertEquals(inks[1], pane.selectedInkColor())
        val changed = requireNotNull(parseRgb("#007BD2"))
        pane.transform(color = changed)
        assertEquals(changed, pane.selectedInkColor())
        pane.undo()
        assertEquals(inks[1], (pane.scene.elements[1] as StrokeElement).colorArgb)
        pane.redo()
        val expected = listOf(inks[0], changed, inks[2])
        val stored = PageCodec.encode(pane.scene)
        val image = Bitmap.createBitmap(384, 144, Bitmap.Config.ARGB_8888)
        val renderer = InkRenderer(failed = { _, error -> throw error })
        val sheet = Sheet(pane, ViewportTransform(), 384f, 144f, PageTemplate.BLANK, null, false)
        renderer.frame = Frame(listOf(sheet), true, 1)
        renderer.onDrawMultiBufferedLayer(Canvas(image), 384, 144, emptyList())
        assertTrue(Color.luminance(image.getPixel(192, 24)) > Color.luminance(inks[0]))
        assertArrayEquals(stored, PageCodec.encode(pane.scene))
        val scene = PageCodec.decode(stored)
        assertEquals(expected, scene.elements.filterIsInstance<StrokeElement>().map { it.colorArgb })
        assertEquals(.38f, (scene.elements.last() as StrokeElement).alpha, 0f)

        val folder = File("../build/reports/m2/feedback/color-samples").apply { mkdirs() }
        File(folder, "page.bin").writeBytes(stored)
        val source = File(folder, "source.pdf")
        val target = File(folder, "ink.pdf")
        val png = File(folder, "ink.png")
        PDDocument().use { pdf ->
            pdf.addPage(PDPage(PDRectangle(384f, 144f)))
            pdf.save(source)
        }
        val original = source.readBytes()
        val plan = PlannedPage("page", 0, 384f, 144f)
        VectorExport.write(source, DocumentPagePlan(listOf(plan)), target, { scene })
        assertArrayEquals(original, source.readBytes())
        PDDocument.load(target).use { pdf ->
            val content = pdf.getPage(0).contents.bufferedReader(Charsets.US_ASCII).use { it.readText() }
            File(folder, "content.txt").writeText(content)
            for (operator in listOf("rg", "RG")) {
                val colors = content.lineSequence().filter { it.endsWith(" $operator") }.map { line ->
                    val (r, g, b) = line.substringBeforeLast(' ').split(' ').map { (it.toFloat() * 255).roundToInt() }
                    Color.rgb(r, g, b)
                }.toList()
                assertEquals(listOf(inks[2], inks[0], changed), colors)
            }
        }
        PngExport.write(null, DocumentPagePlan(listOf(plan.copy(sourcePdfPageIndex = null))), png, { scene })
        val bitmap = BitmapFactory.decodeFile(png.absolutePath)
        assertEquals(3072, bitmap.width)
        assertEquals(1152, bitmap.height)
        assertEquals(inks[0], bitmap.getPixel(1536, 192))
        assertEquals(changed, bitmap.getPixel(1536, 576))
        val marker = bitmap.getPixel(1536, 960)
        assertTrue(Color.red(marker) in 212..216)
        assertTrue(Color.green(marker) in 237..241)
        assertTrue(Color.blue(marker) in 172..176)
    }
}
