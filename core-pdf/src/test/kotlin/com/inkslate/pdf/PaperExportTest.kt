package com.inkslate.pdf

import android.graphics.*
import com.inkslate.canvas.*
import java.io.File
import javax.imageio.ImageIO
import kotlinx.coroutines.runBlocking
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject
import org.apache.pdfbox.rendering.PDFRenderer
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PaperExportTest {
    private val dir = File("../build/reports/polish-w3/samples/exports").apply { mkdirs() }
    private val asset = "paper-01.png"
    private val colors = intArrayOf(0xffe7af70.toInt(),0xff5892ce.toInt(),0xff53b3a3.toInt(),0xffb48ec3.toInt())
    private val original = Bitmap.createBitmap(1200,600,Bitmap.Config.ARGB_8888).also { image ->
        val canvas = Canvas(image)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        colors.forEachIndexed { i,color ->
            paint.color = color
            canvas.drawRect(i*300f,0f,(i+1)*300f,600f,paint)
            paint.color = Color.WHITE
            paint.textSize = 56f
            canvas.drawText(("ABCD")[i].toString(),i*300f+128f,256f,paint)
        }
    }
    private val fill = PlannedPage("p",null,400f,400f,backgroundAssetName=asset)
    private val fit = fill.copy(pageId="q",backgroundMode=BackgroundMode.FIT)
    private val both = DocumentPagePlan(listOf(fill,fit))

    @Before fun init() { SourcePdf.initialize(RuntimeEnvironment.getApplication()) }

    private fun scene(p: PlannedPage) = PageScene(p.pageId,p.width,p.height,listOf(
        StrokeElement("mark",BrushType.BALLPOINT,Color.RED,18f,1f,
            listOf(StrokePoint(40f,240f,1f,0f,0f,1),StrokePoint(360f,240f,1f,0f,0f,2)),1)
    ))

    private fun checkPage(fit: Boolean,pixel: (Int,Int) -> Int) {
        // Coordinates are percent of the finished sheet, regardless of output dimensions.
        fun expect(x: Int,y: Int,rgb: Int) {
            val actual = pixel(x,y)
            for (shift in listOf(0,8,16,24)) assertEquals("fit=$fit ($x,$y) ${actual.toUInt().toString(16)}",
                ((rgb shr shift) and 255).toDouble(),((actual shr shift) and 255).toDouble(),1.0)
        }
        expect(10,35,colors[if (fit) 0 else 1])
        expect(35,35,colors[1])
        expect(65,35,colors[2])
        expect(90,35,colors[if (fit) 3 else 2])
        expect(35,10,if (fit) 0xfffffefa.toInt() else colors[1])
        expect(65,90,if (fit) 0xfffffefa.toInt() else colors[2])
        expect(50,60,Color.RED)
    }

    @Test fun singleStripAndBothThumbnailsPreserveOriginalColorPlacementAndInkOrder() = runBlocking {
        for (p in both.pages) {
            val preview = thumbnail(p,scene(p),null) { assertEquals(asset,it); original }
            checkPage(p==fit) { x,y -> preview.getPixel(x*preview.width/100,y*preview.height/100) }
            dir.resolve("thumb-${p.backgroundMode}.png").outputStream().use {
                assertTrue(preview.compress(Bitmap.CompressFormat.PNG,100,it))
            }
        }
        for (pages in listOf(listOf(fill),listOf(fit),both.pages)) {
            val file = dir.resolve(if (pages.size>1) "strip.png" else "page-${pages.single().backgroundMode}.png")
            PngExport.write(null,DocumentPagePlan(pages),file,{ scene(it) },{ assertEquals(asset,it); original })
            val bitmap = BitmapFactory.decodeFile(file.path)
            assertEquals(bitmap.width*pages.size,bitmap.height)
            for ((i,p) in pages.withIndex()) checkPage(p==fit) { x,y ->
                bitmap.getPixel(x*bitmap.width/100,(i*100+y)*bitmap.width/100)
            }
        }
        assertFalse(original.isRecycled)
        assertEquals(colors[0],original.getPixel(0,0))
    }

    @Test fun vectorPagesClipOneOriginalXObjectBelowInkAndRenderThroughIndependentReader() = runBlocking {
        val file = dir.resolve("shared-paper.pdf")
        var loads = 0
        VectorExport.write(null,both,file,{ scene(it) },{ assertEquals(asset,it); loads++; original })
        assertEquals(1,loads)
        PDDocument.load(file).use { doc ->
            assertEquals(2,doc.numberOfPages)
            val renderer = PDFRenderer(doc)
            val images = both.pages.mapIndexed { i,page ->
                val row = doc.getPage(i)
                val resources = row.resources
                val xObject = resources.getXObject(resources.xObjectNames.single()) as PDImageXObject
                assertEquals(original.width,xObject.width)
                assertEquals(original.height,xObject.height)
                val operators = row.contents.use { it.readBytes().toString(Charsets.ISO_8859_1) }
                assertTrue(operators.indexOf("W\n") in 0 until operators.indexOf(" Do"))
                assertTrue(operators.substringAfter(" Do").contains(" m\n"))
                val image = renderer.renderImage(i)
                ImageIO.write(image,"png",dir.resolve("pdf-${page.backgroundMode}.png"))
                checkPage(page==fit) { x,y -> image.getRGB(x*image.width/100,y*image.height/100) }
                xObject.cosObject
            }
            assertSame(images.first(),images.last())
        }
    }

    @Test fun missingPaperFailsExportAndCannotBeAppliedToSourcePdf() = runBlocking {
        assertTrue(runCatching { fill.copy(sourcePdfPageIndex=0) }.isFailure)
        for (vector in listOf(false,true)) {
            val out = RuntimeEnvironment.getApplication().cacheDir.resolve("unpublished-$vector.tmp")
            val failure = runCatching {
                if (vector) VectorExport.write(null,both,out,{ scene(it) })
                else PngExport.write(null,both,out,{ scene(it) })
            }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertFalse(out.exists())
        }
    }
}
