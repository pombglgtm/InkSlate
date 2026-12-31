package com.inkslate.pdf

import android.graphics.*
import com.inkslate.canvas.*
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.*
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.File
import javax.imageio.ImageIO
import kotlinx.coroutines.runBlocking
import org.apache.pdfbox.pdmodel.PDDocument as DesktopPdf
import org.apache.pdfbox.rendering.PDFRenderer as DesktopRenderer
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TapeExportTest {
    private val dir = File("../build/reports/v1.1-wave-b/samples/export").apply { mkdirs() }
    private val solid = TapeElement("answer",Bounds(60f,55f,256f,95f),0xff4abbb1.toInt(),1,revealed=true)
    private val striped = TapeElement("second",Bounds(80f,138f,256f,172f),0xff8c82ce.toInt(),2,.25f,TapeStyle.STRIPED)
    private val stroke = StrokeElement("ink",BrushType.BALLPOINT,Color.BLACK,12f,1f,
        listOf(StrokePoint(30f,75f,.5f,0f,0f,1L),StrokePoint(289f,75f,.5f,0f,0f,2L)),0)
    private val sheet = PageScene("study",320f,220f,listOf(stroke,solid,striped))
    private val note = PlannedPage(sheet.pageId,null,sheet.width,sheet.height)

    @Before fun prepare() { SourcePdf.initialize(RuntimeEnvironment.getApplication()) }

    private fun verify(kept: Boolean,pixel: (Int,Int)->Int) {
        // Directly over the old black line: opaque even though the tape is revealed on screen.
        assertEquals(if (kept) solid.colorArgb else Color.BLACK,pixel(160,75))
        assertEquals(Color.BLACK,pixel(44,75))
        val colors = (115..230).map { x -> pixel(x,155) }
        if (kept) {
            assertTrue(colors.contains(striped.colorArgb))
            assertTrue(colors.contains(striped.stripeColor))
            assertTrue(colors.count { it==striped.colorArgb } > colors.size/2)
            assertTrue(colors.all { Color.red(it) in 138..174 && Color.alpha(it)==255 })
            assertEquals(255,Color.alpha(pixel(240,178)))
            assertTrue(Color.red(pixel(240,178)) < 180) // rotated edge
        } else assertTrue(colors.all { Color.red(it) >= 249 })
        assertTrue(Color.red(pixel(73,175)) >= 249)
    }

    @Test fun singleAndLongPngHideByDefaultOrForceOpaqueWithoutChangingTheCover() = runBlocking {
        val bytes = PageCodec.encode(sheet)
        for (count in 1..2) {
            val plan = DocumentPagePlan(List(count) { note.copy(pageId="sheet-$it") })
            for (keep in listOf(false,true)) {
                val out = dir.resolve("png-$count-$keep.png")
                val load: suspend (PlannedPage) -> PageScene = { sheet.copy(pageId=it.pageId) }
                if (keep) PngExport.write(null,plan,out,load,keepTape=true)
                else PngExport.write(null,plan,out,load)
                val bmp = BitmapFactory.decodeFile(out.path)
                assertTrue(bmp.width>=360)
                for (i in 0 until count) verify(keep) { x,y ->
                    bmp.getPixel(x*bmp.width/320,(i*220+y)*bmp.height/(count*220))
                }
            }
        }
        val visible = thumbnail(note,sheet,null)
        assertTrue(Color.red(visible.getPixel(128,60)) in 4..18)
        val hidden = thumbnail(note,sheet.forExport(true),null)
        assertEquals(solid.colorArgb,hidden.getPixel(128,60))
        assertArrayEquals(bytes,PageCodec.encode(sheet))
    }

    @Test fun rotatedVectorMasksRetainSourceStreamsTextAndOriginalColorWithoutRasterizing() = runBlocking {
        val source = dir.resolve("source.pdf")
        PDDocument().use { doc ->
            repeat(4) { i ->
                val page = PDPage(PDRectangle(480f,480f)).apply {
                    rotation=i*90
                    cropBox=if (i%2==0) PDRectangle(18f,23f,320f,220f) else PDRectangle(18f,23f,220f,320f)
                }
                doc.addPage(page)
                PDPageContentStream(doc,page).use {
                    it.beginText()
                    it.setFont(PDType1Font.HELVETICA,12f)
                    it.newLineAtOffset(21f,38f)
                    it.showText("Study $i")
                    it.endText()
                }
            }
            doc.save(source)
        }
        val prior = source.readBytes()
        val plan = DocumentPagePlan(List(4) { note.copy(pageId="page-$it",sourcePdfPageIndex=it) })
        for (keep in listOf(false,true)) {
            val out = dir.resolve("vector-$keep.pdf")
            val load: suspend (PlannedPage) -> PageScene = { sheet.copy(pageId=it.pageId) }
            if (keep) VectorExport.write(source,plan,out,load,keepTape=true)
            else VectorExport.write(source,plan,out,load)
            PDDocument.load(source).use { old -> PDDocument.load(out).use { doc ->
                repeat(4) { i ->
                    val p = doc.getPage(i)
                    assertEquals(i*90,p.rotation)
                    val raw = old.getPage(i).contentStreams.next().cosObject.createRawInputStream().use { it.readBytes() }
                    val streams = p.contentStreams.asSequence().toList()
                    assertTrue(streams.any { it.cosObject.createRawInputStream().use { bytes -> bytes.readBytes() }.contentEquals(raw) })
                    val text = PDFTextStripper().apply { sortByPosition=true; startPage=i+1; endPage=i+1 }.getText(doc)
                    assertTrue("rotation=${i*90} text=$text",text.contains("Study $i"))
                    assertFalse(p.resources.xObjectNames.iterator().hasNext())
                    val stream = streams.last().toByteArray().decodeToString()
                    val corner = p.box().pdf(solid.frame.corners.first())
                    assertEquals(keep,stream.contains("${corner.x.toInt()} ${corner.y.toInt()} m"))
                    assertEquals(keep,stream.contains("W\n"))
                    for (name in p.resources.extGStateNames) {
                        val state = p.resources.getExtGState(name).cosObject
                        assertEquals(1f,state.getFloat(COSName.CA),0f)
                        assertEquals(1f,state.getFloat(COSName.CA_NS),0f)
                    }
                }
            } }
            DesktopPdf.load(out).use { doc ->
                val renderer = DesktopRenderer(doc)
                repeat(4) { i ->
                    val image = renderer.renderImage(i,2f)
                    assertEquals(640,image.width)
                    assertEquals(440,image.height)
                    ImageIO.write(image,"png",dir.resolve("vector-$keep-${i*90}.png"))
                    verify(keep) { x,y -> image.getRGB(x*2,y*2) }
                }
            }
            assertArrayEquals(prior,source.readBytes())
        }
    }
}
