package com.inkslate.pdf

import android.graphics.Bitmap
import android.graphics.Color
import com.inkslate.canvas.*
import com.tom_roush.pdfbox.pdmodel.*
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import java.io.File
import javax.imageio.ImageIO
import kotlinx.coroutines.runBlocking
import org.apache.pdfbox.pdmodel.PDDocument as DesktopPdf
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject
import org.apache.pdfbox.rendering.PDFRenderer
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PageSubsetExportTest {
    private val out = File("../build/reports/v1.1.0/samples/export").apply { mkdirs() }

    @Test fun sparseLogicalSubsetRetainsEncodedStreamsAllRotationsBlankPaperAndOneReusableImage() = runBlocking {
        SourcePdf.initialize(RuntimeEnvironment.getApplication())
        val source = out.resolve("rotated-source.pdf")
        PDDocument().use { pdf ->
            repeat(6) { i ->
                val sheet = PDPage(PDRectangle(380f,380f)).apply {
                    rotation = (i % 4)*90
                    cropBox = if (i%2==0) PDRectangle(15f,21f,320f,220f) else PDRectangle(15f,21f,220f,320f)
                }
                pdf.addPage(sheet)
                // Use two independent, unique, compressed streams for each original page.
                repeat(2) { section ->
                    PDPageContentStream(pdf,sheet,PDPageContentStream.AppendMode.APPEND,true).use {
                        it.addRect(30f+i*3f,40f+section*14f,25f+i,10f)
                        it.fill()
                    }
                }
            }
            pdf.save(source)
        }
        val bytes = source.readBytes()
        val encoded = PDDocument.load(source).use { pdf -> pdf.pages.map { sheet ->
            sheet.contentStreams.asSequence().map { it.cosObject.createRawInputStream().use { s -> s.readBytes() } }.toList()
        } }
        val originals = List(6) { PlannedPage("s$it",it,320f,220f) }
        val paper = PlannedPage("paper",null,320f,220f,backgroundAssetName="paper.png")
        val pages = listOf(originals[2],originals[4],paper,originals[0],
            PlannedPage("blank",null,320f,220f),originals[3],originals[5],
            paper.copy(pageId="fit",backgroundMode=BackgroundMode.FIT),originals[1])
        val selected = PageRange.parse("8-9, 1，3-6 4",pages.size)
        val subset = DocumentPagePlan(pages.filterIndexed { i,_ -> i+1 in selected })
        assertEquals(listOf(2,null,0,null,3,null,1),subset.pages.map { it.sourcePdfPageIndex })
        val mask = TapeElement("t",Bounds(110f,89f,220f,131f),0xff4abbb1.toInt(),2,revealed=true)
        val ink = StrokeElement("stroke",BrushType.BALLPOINT,Color.BLACK,10f,1f,listOf(
            StrokePoint(57f,110f,.6f,0f,0f,1),StrokePoint(252f,110f,.6f,0f,0f,18)),0)
        val original = Bitmap.createBitmap(200,90,Bitmap.Config.ARGB_8888).apply { eraseColor(0xfffee699.toInt()) }
        for (keep in listOf(false,true)) {
            val result = out.resolve("mixed-subset-$keep.pdf")
            val visited = mutableListOf<String>()
            var decoded = 0
            VectorExport.write(source,subset,result,{ p ->
                visited += p.pageId
                PageScene(p.pageId,p.width,p.height,if (p.pageId=="blank") emptyList() else listOf(ink,mask))
            },{ assertEquals("paper.png",it); decoded++; original },keep)
            assertEquals(subset.pages.map { it.pageId },visited)
            assertEquals(1,decoded)
            DesktopPdf.load(result).use { pdf ->
                assertEquals(7,pdf.numberOfPages)
                val renderer = PDFRenderer(pdf)
                val paperObjects = mutableListOf<Any>()
                subset.pages.forEachIndexed { i,plan ->
                    val page = pdf.getPage(i)
                    val index = plan.sourcePdfPageIndex
                    val pixels = renderer.renderImage(i,1f)
                    assertEquals(320,pixels.width)
                    assertEquals(220,pixels.height)
                    ImageIO.write(pixels,"png",out.resolve("mixed-$keep-${plan.pageId}.png"))
                    if (index != null) {
                        assertEquals(index*90,page.rotation)
                        val streams = page.contentStreams.asSequence().map {
                            it.cosObject.createRawInputStream().use { s -> s.readBytes() }
                        }.toList()
                        assertEquals(2,encoded[index].size)
                        val positions = encoded[index].map { expected -> streams.indexOfFirst { it.contentEquals(expected) } }
                        assertTrue(positions[0]>=0 && positions[0]<positions[1])
                        assertTrue(page.resources.xObjectNames.none())
                    } else if (plan.backgroundAssetName!=null) {
                        val x = page.resources.getXObject(page.resources.xObjectNames.single()) as PDImageXObject
                        assertEquals(200,x.width)
                        assertEquals(90,x.height)
                        paperObjects.add(x.cosObject)
                        val fill = plan.backgroundMode == BackgroundMode.FILL
                        assertEquals(if (fill) 0xfffee699.toInt() else 0xfffffefa.toInt(),pixels.getRGB(160,8))
                    } else {
                        assertEquals(0xfffffefa.toInt(),pixels.getRGB(160,110))
                        return@forEachIndexed
                    }
                    assertEquals(if (keep) mask.colorArgb else Color.BLACK,pixels.getRGB(160,110))
                    assertEquals(Color.BLACK,pixels.getRGB(74,110))
                }
                assertEquals(2,paperObjects.size)
                assertSame(paperObjects.first(),paperObjects.last())
            }
            assertArrayEquals(bytes,source.readBytes())
            assertTrue(mask.revealed)
            println("VECTOR keepTape=$keep visited=$visited originalStreams=8 imageDecodes=$decoded")
        }
    }
}
