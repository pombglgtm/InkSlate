package com.inkslate.pdf

import android.graphics.*
import com.inkslate.canvas.*
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.*
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.rendering.PDFRenderer
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.File
import javax.imageio.ImageIO
import org.apache.pdfbox.pdmodel.PDDocument as DesktopPdf
import org.apache.pdfbox.rendering.PDFRenderer as DesktopRenderer
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RichContentExportTest {
    private val dir = File("../build/reports/m3/samples",System.getProperty("inkslate.samples") ?: "local")
        .apply { mkdirs() }
    private val note = PlannedPage("p",null,512f,320f)
    private val ink = 0xff18243a.toInt()
    private val text = TextElement("caption",Bounds(20f,10f,480f,164f),ink,1,
        "# 中文 InkSlate\n- [x] **完成** task\n- [ ] *斜体* Test\n* 条目",fontSize=20f)
    private val horizontal = ShapeGeometry(ShapeKind.LINE,listOf(Vec2(10f,178f),Vec2(490f,178f)))
        .element("line",Preset(BrushType.DASHED,Color.RED,4f),.9f,2)
    private val photo = Bitmap.createBitmap(64,64,Bitmap.Config.ARGB_8888).also { image ->
        image.eraseColor(Color.BLUE)
        Canvas(image).drawRect(32f,0f,64f,64f,Paint().apply { color = Color.GREEN })
    }
    private val rectangle = ImageElement("photo",Bounds(20f,196f,120f,296f),-1,3,"a.png",
        cropRect=Bounds(.25f,.25f,.75f,.75f))
    private val triangle = rectangle.copy(id="triangle",frame=Bounds(160f,196f,260f,296f),zIndex=4,
        rotation=(Math.PI/2).toFloat(),cropRect=null,cropPolygon=listOf(Vec2(0f,0f),Vec2(1f,0f),Vec2(0f,1f)))
    private val dot = StrokeElement("dot",BrushType.BALLPOINT,Color.MAGENTA,16f,1f,
        listOf(StrokePoint(84f,246f,1f,0f,0f,1)),5)
    private val dashed = dot.copy(id="dash",brushType=BrushType.DASHED,baseWidth=3f,colorArgb=Color.RED,
        points=listOf(dot.points.first().at(Vec2(278f,224f)),dot.points.first().at(Vec2(492f,224f))))
    private val scene = PageScene("p",512f,320f,listOf(dot,triangle,text,rectangle,horizontal,dashed))
    private fun image(name: String): Bitmap {
        assertEquals("a.png",name)
        return photo
    }

    @Before fun initialize() { SourcePdf.initialize(RuntimeEnvironment.getApplication()) }

    private fun raster(pdf: PDDocument,i: Int,width: Int = 512,height: Int = 320): Bitmap {
        val bitmap = Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        val g = Canvas(bitmap)
        PDFRenderer(pdf).renderPageToGraphics(i,Paint().apply { color=Color.WHITE },g)
        return bitmap
    }

    private fun assertPicture(b: Bitmap, scale: Int, checkImages: Boolean = true) {
        fun pixel(x: Int,y: Int) = b.getPixel(x*scale,y*scale)
        fun dark(x: Int,y: Int) = Color.red(pixel(x,y)) < 120
        val letters = listOf(20,52).map { x ->
            (10..54).flatMap { y -> (x until x+32).map { p -> dark(p,y) } }
        }
        assertTrue("Chinese ink missing: "+letters.map { it.count { k -> k } },
            letters.all { glyph -> glyph.count { it } > 90 })
        assertNotEquals("identical placeholder glyphs",letters[0],letters[1])
        assertTrue((56..145).count { y -> (20..230).any { x -> dark(x,y) } } > 40)
        for ((range,y) in listOf((10..490) to 178,(278..492) to 224)) {
            val signal = range.map { Color.green(pixel(it,y)) < 120 }
            assertTrue("no dashed foreground and gaps",signal.zipWithNext().count { it.first != it.second } > 6)
        }
        if (!checkImages) return
        assertTrue(Color.red(pixel(32,246)) > 240)
        assertEquals(Color.BLUE,pixel(54,246))
        assertEquals(Color.GREEN,pixel(82,260))
        assertEquals(Color.MAGENTA,pixel(84,246))
        assertEquals(Color.BLUE,pixel(244,216))
        assertEquals(Color.GREEN,pixel(244,258))
        assertTrue(Color.red(pixel(174,278)) > 240)
    }

    @Test fun excerptImageAndSourceBadgeSurvivePngAndIndependentVectorReader() = runBlocking {
        val out = File("../build/reports/m4/samples",System.getProperty("inkslate.samples") ?: "local").apply { mkdirs() }
        val plan = DocumentPagePlan(listOf(note))
        val card = ExcerptCardElement("c",Bounds(20f,20f,340f,260f),-1,0,"link",assetName="a.png",
            sourceTitle="原文",sourceDocId="pdf",sourcePageIndex=4)
        val page = PageScene("p",512f,320f,listOf(card))
        val png = out.resolve("card.png")
        val pdf = out.resolve("card.pdf")
        PngExport.write(null,plan,png,{ page },loadImage=::image)
        VectorExport.write(null,plan,pdf,{ page },loadImage=::image)
        val bitmap = BitmapFactory.decodeFile(png.path)
        val scale = bitmap.width/512
        assertEquals(Color.BLUE,bitmap.getPixel(60*scale,60*scale))
        assertEquals(Color.GREEN,bitmap.getPixel(290*scale,60*scale))
        assertEquals(CARD_BAND,bitmap.getPixel(300*scale,250*scale))
        DesktopPdf.load(pdf).use { doc ->
            val pixels = DesktopRenderer(doc).renderImage(0)
            assertEquals(Color.BLUE,pixels.getRGB(60,60))
            assertEquals(Color.GREEN,pixels.getRGB(290,60))
            assertEquals(CARD_BAND,pixels.getRGB(300,250))
            assertTrue((232..258).any { y -> (21..135).any { x -> Color.red(pixels.getRGB(x,y)) < 90 } })
            val resources = doc.getPage(0).resources
            assertTrue(resources.propertiesNames.map { resources.getProperties(it).cosObject }
                .any { it.getString(org.apache.pdfbox.cos.COSName.ACTUAL_TEXT)?.contains("P.5") == true })
        }
    }

    @Test fun markdownChineseInkAndTransformedClipsAppearInVectorAndPng() = runBlocking {
        val plan = DocumentPagePlan(listOf(note))
        val png = File(dir,"rich.png")
        val pdf = File(dir,"rich.pdf")
        PngExport.write(null,plan,png,{ scene },loadImage=::image)
        VectorExport.write(null,plan,pdf,{ scene },loadImage=::image)
        assertPicture(BitmapFactory.decodeFile(png.path),6)
        PDDocument.load(pdf).use { doc ->
            val page = doc.getPage(0)
            val stream = page.contentStreams.asSequence().last().toByteArray().decodeToString()
            assertTrue(stream.lines().count { it.endsWith(" d") } >= 2)
            assertTrue(stream.lines().count { it == "W*" } >= 2)
            assertTrue(stream.lines().count { it.endsWith(" l") } > 200)
            assertEquals(1,page.resources.xObjectNames.count())
            val properties = page.resources.propertiesNames.map { page.resources.getProperties(it).cosObject }
            assertTrue(properties.any { it.getString(COSName.ACTUAL_TEXT)?.contains("中文 InkSlate") == true })
            val pixels = raster(doc,0)
            File(dir,"rich-android-reader.png").outputStream().use { pixels.compress(Bitmap.CompressFormat.PNG,100,it) }
            assertPicture(pixels,1,checkImages=false)
        }
        // Android PDFBox's Canvas renderer does not apply image masks reliably.
        // Render the delivered PDF on an independent Java2D backend, including all images.
        DesktopPdf.load(pdf).use { doc ->
            val sample = File(dir,"rich-from-pdf.png")
            ImageIO.write(DesktopRenderer(doc).renderImage(0,2f),"png",sample)
            assertPicture(BitmapFactory.decodeFile(sample.path),2)
        }
    }

    @Test fun fourRotationsKeepEncodedSourceStreamAndSelectableText() = runBlocking {
        val source = File(dir,"rich-source.pdf")
        val result = File(dir,"rich-rotated.pdf")
        PDDocument().use { doc ->
            repeat(4) { i ->
                val page = PDPage(PDRectangle(620f,620f)).apply {
                    rotation = i*90
                    cropBox = if (i%2 == 0) PDRectangle(17f,29f,512f,320f) else PDRectangle(17f,29f,320f,512f)
                }
                doc.addPage(page)
                PDPageContentStream(doc,page).use {
                    it.beginText()
                    it.setFont(PDType1Font.HELVETICA,12f)
                    it.newLineAtOffset(62f,104f)
                    it.showText("Retain source $i")
                    it.endText()
                    it.addRect(1f,1f,2f,2f)
                    it.clip()
                }
            }
            doc.save(source)
        }
        val original = source.readBytes()
        val pages = List(4) { note.copy(pageId="s$it",sourcePdfPageIndex=it) }
        VectorExport.write(source,DocumentPagePlan(pages),result,{ scene.copy(pageId=it.pageId) },loadImage=::image)
        assertArrayEquals(original,source.readBytes())
        DesktopPdf.load(result).use { doc ->
            val renderer = DesktopRenderer(doc)
            pages.indices.forEach { index ->
                val proof = File(dir,"rich-" + index*90 + ".png")
                ImageIO.write(renderer.renderImage(index,2f),"png",proof)
                assertPicture(BitmapFactory.decodeFile(proof.path),2)
            }
        }
        PDDocument.load(source).use { old ->
            PDDocument.load(result).use { doc ->
                pages.indices.forEach { i ->
                    val extracted = PDFTextStripper().apply {
                        sortByPosition = true
                        startPage = i+1
                        endPage = i+1
                    }.getText(doc)
                    assertTrue("source $i: "+extracted,extracted.contains("Retain source $i"))
                    val raw = old.getPage(i).contentStreams.next().cosObject.createRawInputStream().use { it.readBytes() }
                    val streams = doc.getPage(i).contentStreams.asSequence().toList()
                    assertTrue(streams.any { s -> s.cosObject.createRawInputStream().use { it.readBytes() }.contentEquals(raw) })
                    val appended = streams.last().toByteArray().decodeToString()
                    assertTrue(appended.contains("W*") && appended.contains("BDC"))
                    assertEquals(i*90,doc.getPage(i).rotation)
                    val point = doc.getPage(i).box().pdf(Vec2(45f,221f))
                    assertTrue("crop path $i",appended.contains("${point.x.toInt()} ${point.y.toInt()} m"))
                }
            }
        }
    }

    @Test fun rotatedWrappingTasksUseTheSameHitAreasAndLayoutAsBothExports() = runBlocking {
        val block = text.copy(frame=Bounds(156f,20f,356f,300f),rotation=(Math.PI/2).toFloat(),
            markdownText="## 标题\n**bold** *italic* 一段需要换行的内容\n- [ ] 待办")
        val layout = RichLayout(block)
        val mark = layout.markers.single()
        assertTrue(layout.runs.map { it.baseline }.distinct().size >= 4)
        assertTrue(layout.runs.any { it.paint.typeface.isBold })
        assertTrue(layout.runs.any { it.paint.typeface.isItalic })
        assertNull(block.taskAt(mark.box.center))
        val tick = block.toWorld(mark.box.center)
        assertEquals(2,block.taskAt(tick))
        val item = block.toggle(2)
        assertTrue(RichLayout(item).markers.single().checked == true)
        val plan = DocumentPagePlan(listOf(note))
        val pdf = File(dir,"checked.pdf")
        val png = File(dir,"checked.png")
        val checked = scene.copy(elements=listOf(item))
        VectorExport.write(null,plan,pdf,{checked})
        PngExport.write(null,plan,png,{checked})
        val bitmap = BitmapFactory.decodeFile(png.path)
        DesktopPdf.load(pdf).use { doc ->
            val proof = DesktopRenderer(doc).renderImage(0,6f)
            val p = item.toWorld(mark.tick[1])*6f
            assertTrue(Color.red(bitmap.getPixel(p.x.toInt(),p.y.toInt())) < 120)
            assertTrue(Color.red(proof.getRGB(p.x.toInt(),p.y.toInt())) < 120)
        }
    }

    @Test fun fourQuadrantsTranslatedBeforeBoundingPngAndVector() = runBlocking {
        val far = listOf(-50000f,50000f).flatMap { x -> listOf(-50000f,50000f).map { y ->
            dot.copy(id="$x-$y",baseWidth=640f,points=listOf(dot.points.single().at(Vec2(x,y))))
        } }
        val normalized = InfiniteCanvas.export(scene.copy(elements=far))!!
        val sheet = note.copy(width=normalized.width,height=normalized.height)
        val plan = DocumentPagePlan(listOf(sheet))
        val pdf = File(dir,"quadrants.pdf")
        val png = File(dir,"quadrants.png")
        VectorExport.write(null,plan,pdf,{ normalized })
        PngExport.write(null,plan,png,{ normalized })
        val pixels = BitmapFactory.decodeFile(png.path)
        assertTrue(maxOf(pixels.width,pixels.height) <= 3072)
        PDDocument.load(pdf).use { document ->
            val page = document.getPage(0)
            assertTrue(page.mediaBox.width <= 14400.01f)
            val content = page.contentStreams.next().toByteArray().decodeToString()
            val moves = Regex("([0-9.]+) ([0-9.]+) m").findAll(content).map {
                Vec2(it.groupValues[1].toFloat(),it.groupValues[2].toFloat())
            }.toList()
            assertEquals(4,moves.size)
            for (item in normalized.elements.filterIsInstance<StrokeElement>()) {
                val pos = item.points.single().pos
                assertTrue(moves.any { (it-page.box().pdf(pos)).length() < item.baseWidth })
                val x = (pos.x*pixels.width/sheet.width).toInt()
                val y = (pos.y*pixels.height/sheet.height).toInt()
                assertTrue(x in 20..pixels.width-20 && y in 20..pixels.height-20)
                assertEquals(Color.MAGENTA,pixels.getPixel(x,y))
            }
        }
    }

    @Test fun mixedEmojiFallsBackLocallyWithoutRasterizingItsChineseOrLatinNeighbors() = runBlocking {
        val mixed = text.copy(markdownText="# 中文 😀 InkSlate")
        val sample = File(dir,"mixed-unicode.pdf")
        VectorExport.write(null,DocumentPagePlan(listOf(note)),sample,{ scene.copy(elements=listOf(mixed)) })
        PDDocument.load(sample).use { doc ->
            val page = doc.getPage(0)
            val content = page.contentStreams.asSequence().last().toByteArray().decodeToString()
            assertTrue("glyph outlines missing",content.lines().count { it.endsWith(" l") } > 100)
            val properties = page.resources.propertiesNames.map { page.resources.getProperties(it).cosObject }
            assertTrue(properties.any { it.getString(COSName.ACTUAL_TEXT) == "中文 😀 InkSlate" })
            val image = page.resources.getXObject(page.resources.xObjectNames.single())
                as com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
            assertTrue("rasterized more than the emoji",image.width in 1..288)
        }
        DesktopPdf.load(sample).use { doc ->
            val raster = DesktopRenderer(doc).renderImage(0,2f)
            ImageIO.write(raster,"png",File(dir,"mixed-unicode.png"))
            fun coverage(left: Int,right: Int,predicate: (Int)->Boolean) = (left*2 until right*2).sumOf { x ->
                (20..105).count { y -> predicate(raster.getRGB(x,y)) }
            }
            assertTrue(coverage(20,84) { Color.red(it)<120 }>650)
            assertTrue(coverage(94,122) { Color.red(it)>180 && Color.blue(it)<100 }>180)
            assertTrue(coverage(145,310) { Color.red(it)<120 }>500)
        }
    }
}
