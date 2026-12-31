package com.inkslate.pdf

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import com.inkslate.canvas.*
import com.tom_roush.pdfbox.pdmodel.*
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import java.io.File
import javax.imageio.ImageIO
import kotlinx.coroutines.runBlocking
import org.apache.pdfbox.pdmodel.PDDocument as DesktopPdf
import org.apache.pdfbox.rendering.PDFRenderer
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MarginExportTest {
    private val out = File("../build/reports/v1.2.0-rc1/samples/export").apply { mkdirs() }
    private val edges = PageMargins(63f,121f,40f,83f,PageTemplate.GRID)
    private val pages = DocumentPagePlan(List(4) { PlannedPage("p$it",it,300f,200f,margins=edges) })
    private val ink = TapeElement("mask",Bounds(22f,75f,53f,124f),Color.RED,1)
    private val inside = TapeElement("inside",Bounds(90f,110f,120f,128f),Color.BLUE,1)
    private fun scene(page: PlannedPage) = PageScene(page.pageId,page.totalW,page.totalH,listOf(inside,ink))
    private fun source(): File {
        SourcePdf.initialize(RuntimeEnvironment.getApplication())
        val file = out.resolve("source.pdf")
        PDDocument().use { pdf ->
            for (i in 0..3) {
                val sheet = PDPage(PDRectangle(-15f,-33f,450f,480f)).apply {
                    rotation = i*90
                    cropBox = if (i%2==0) PDRectangle(21f,30f,300f,200f) else PDRectangle(21f,30f,200f,300f)
                }
                pdf.addPage(sheet)
                PDPageContentStream(pdf,sheet).use {
                    // Content behind the source crop must not appear after its expansion.
                    it.setNonStrokingColor(1f,0f,1f)
                    it.addRect(-15f,-33f,450f,480f)
                    it.fill()
                    it.setNonStrokingColor(0f,1f,0f)
                    it.addRect(21f,30f,sheet.cropBox.width,sheet.cropBox.height)
                    it.fill()
                }
            }
            pdf.save(file)
        }
        return file
    }

    @Test fun asymmetricInsetsExpandBothBoxesAndCropOnlyKeepsTheSourceAndClipsTranslatedInk() = runBlocking {
        val source = source()
        val bytes = source.readBytes()
        val raw = DesktopPdf.load(source).use { pdf -> pdf.pages.map { sheet ->
            sheet.contentStreams.next().cosObject.createRawInputStream().use { it.readBytes() }
        } }
        // Expected physical left, bottom, right and top expansions in unrotated user space.
        val axes = listOf(listOf(63,83,121,40),listOf(40,63,83,121),listOf(121,40,63,83),listOf(83,121,40,63))
        for (only in listOf(false,true)) {
            val result = out.resolve(if (only) "original.pdf" else "expanded.pdf")
            VectorExport.write(source,pages,result,::scene,keepTape=true,originalOnly=only)
            DesktopPdf.load(result).use { pdf ->
                assertEquals(4,pdf.numberOfPages)
                val renderer = PDFRenderer(pdf)
                for (i in 0..3) {
                    val page = pdf.getPage(i)
                    val (l,b,r,t) = if (only) listOf(0,0,0,0) else axes[i]
                    assertEquals(i*90,page.rotation)
                    assertEquals(listOf(-15f-l,-33f-b,435f+r,447f+t),page.mediaBox.run {
                        listOf(lowerLeftX,lowerLeftY,upperRightX,upperRightY)
                    })
                    val w = if (i%2==0) 300f else 200f
                    assertEquals(listOf(21f-l,30f-b,21f+w+r,530f-w+t),page.cropBox.run {
                        listOf(lowerLeftX,lowerLeftY,upperRightX,upperRightY)
                    })
                    assertTrue(page.contentStreams.asSequence().any { stream ->
                        stream.cosObject.createRawInputStream().use { it.readBytes().contentEquals(raw[i]) }
                    })
                    assertFalse(page.resources.xObjectNames.any())
                    val image = renderer.renderImage(i)
                    ImageIO.write(image,"png",out.resolve("readback-$i-$only.png"))
                    assertEquals(if (only) 300 else 484,image.width)
                    assertEquals(if (only) 200 else 323,image.height)
                    assertEquals(Color.GREEN,image.getRGB(150,120))
                    assertEquals(Color.BLUE,if (only) image.getRGB(42,80) else image.getRGB(105,120))
                    assertEquals(if (only) Color.GREEN else Color.RED,image.getRGB(40,100))
                    val rgb = image.getRGB(0,0,image.width,image.height,null,0,image.width)
                    assertEquals(0,rgb.count { it == Color.MAGENTA })
                    if (!only) {
                        assertEquals(0xffdce4e7.toInt(),image.getRGB(410,64))
                        assertEquals(0xfffffefa.toInt(),image.getRGB(410,69))
                    }
                    println("rotation=${page.rotation} originalOnly=$only media=${page.mediaBox} crop=${page.cropBox} raw=${raw[i].size} hiddenPink=0")
                }
            }
        }
        assertArrayEquals(bytes,source.readBytes())
    }

    @Test fun singleLongThumbnailAndVectorKeepOriginalPaperInsetAndNotesOutsideIt() = runBlocking {
        SourcePdf.initialize(RuntimeEnvironment.getApplication())
        val plan = PlannedPage("paper",null,300f,200f,backgroundAssetName="blue.png",margins=edges)
        val bitmap = Bitmap.createBitmap(30,20,Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
        val sample = scene(plan)
        val thumb = thumbnail(plan,sample,null) { bitmap }
        out.resolve("thumbnail.png").outputStream().use { assertTrue(thumb.compress(Bitmap.CompressFormat.PNG,100,it)) }
        fun checkPixels(image: Bitmap,index: Int=0) {
            fun pixel(x: Int,y: Int) = image.getPixel(x*image.width/484,(index*323+y)*image.width/484)
            assertEquals(Color.GREEN,pixel(150,120))
            assertEquals(Color.BLUE,pixel(105,120))
            assertEquals(Color.RED,pixel(40,100))
            assertNotEquals(Color.GREEN,pixel(410,69))
        }
        checkPixels(thumb)
        for (n in 1..2) {
            val result = out.resolve("paper-$n.png")
            val sheets = DocumentPagePlan(List(n) { plan.copy(pageId="p$it") })
            PngExport.write(null,sheets,result,::scene,{ bitmap },keepTape=true)
            val image = BitmapFactory.decodeFile(result.path)
            assertEquals((image.width*323/484)*n,image.height)
            for (i in 0 until n) checkPixels(image,i)
        }
        val result = out.resolve("paper.pdf")
        VectorExport.write(null,DocumentPagePlan(listOf(plan)),result,::scene,{bitmap},keepTape=true,originalOnly=true)
        DesktopPdf.load(result).use { pdf ->
            val image = PDFRenderer(pdf).renderImage(0)
            assertEquals(484,image.width)
            assertEquals(323,image.height)
            assertEquals(Color.GREEN,image.getRGB(150,120))
            assertEquals(Color.BLUE,image.getRGB(105,120))
            assertEquals(Color.RED,image.getRGB(40,100))
            assertNotEquals(Color.GREEN,image.getRGB(410,69))
        }
    }
}
