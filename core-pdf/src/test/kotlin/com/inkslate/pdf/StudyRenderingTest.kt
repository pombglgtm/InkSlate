package com.inkslate.pdf

import android.graphics.*
import com.inkslate.canvas.*
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.*
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.*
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
class StudyRenderingTest {
    private val dir = File("../build/reports/polish-w2/samples/pdf").apply { mkdirs() }
    private val cards = TextAlignment.entries.mapIndexed { i,align ->
        val y = 20f+88*i
        TextElement("t$i",Bounds(24f,y,360f,y+76),0xff18243a.toInt(),i,
            "- [x] 例题 **Study**\n- [ ] *Read* 02",fontSize=20f,
            alignment=align,fill=NoteFill.entries[i+1],border=true)
    }
    private val page = PageScene("study",384f,300f,cards)
    private val note = PlannedPage(page.pageId,null,page.width,page.height)

    @Before fun initialize() { SourcePdf.initialize(RuntimeEnvironment.getApplication()) }

    @Test fun matrixReversesLumaPreservesEveryChannelDifferenceAndNeverClips() {
        val a = pdfNightMatrix().array
        fun y(r: Float,g: Float,b: Float) = .299f*r+.587f*g+.114f*b
        for (r in 0..255 step 15) for (g in 0..255 step 15) for (b in 0..255 step 15) {
            fun channel(i: Int) = a[i]*r+a[i+1]*g+a[i+2]*b+a[i+3]*127+a[i+4]
            val red=channel(0)
            val green=channel(5)
            val blue=channel(10)
            assertTrue(minOf(red,green,blue)>=0f && maxOf(red,green,blue)<=255f)
            assertEquals(127f,channel(15),0f)
            assertEquals(226f-y(r.toFloat(),g.toFloat(),b.toFloat())*196f/255f,y(red,green,blue),.0001f)
            assertEquals((r-g)*.22f,red-green,.0001f)
            assertEquals((g-b)*.22f,green-blue,.0001f)
        }
        val original=Bitmap.createBitmap(5,1,Bitmap.Config.ARGB_8888)
        val colors=listOf(Color.WHITE,Color.BLACK,Color.RED,Color.GREEN,Color.BLUE)
        colors.forEachIndexed { i,c -> original.setPixel(i,0,c) }
        val generation=original.generationId
        val out=Bitmap.createBitmap(5,1,Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(original,0f,0f,Paint().apply { colorFilter=ColorMatrixColorFilter(pdfNightMatrix()) })
        assertEquals(NIGHT_PAPER,out.getPixel(0,0))
        assertEquals(Color.rgb(226,226,226),out.getPixel(1,0))
        assertTrue(Color.red(out.getPixel(2,0))>Color.green(out.getPixel(2,0))+50)
        assertTrue(Color.green(out.getPixel(3,0))>Color.blue(out.getPixel(3,0))+50)
        assertTrue(Color.blue(out.getPixel(4,0))>Color.red(out.getPixel(4,0))+50)
        assertEquals(generation,original.generationId)
        colors.forEachIndexed { i,c -> assertEquals(c,original.getPixel(i,0)) }
    }

    @Test fun rotatedTasksFollowTheirOwnAlignmentIncludingEmptyTasksAndWrappedRuns() {
        for (card in cards) {
            val item = card.copy(rotation=.41f,frame=Bounds(30f,10f,245f,480f),
                markdownText="- [ ] Test\n- [x] **several words** 调整至自动换行\n- [ ] ")
            val layout = RichLayout(item)
            assertEquals(3,layout.markers.size)
            assertTrue(layout.runs.map { it.baseline }.distinct().size>=3)
            for ((i,marker) in layout.markers.withIndex()) {
                val hit=item.toWorld(marker.box.center)
                assertEquals(i,item.taskAt(hit))
                assertNotEquals(item,item.toggle(i))
                assertEquals(item,item.toggle(i).toggle(i))
            }
            val box=layout.markers.first().box
            if (item.alignment!=TextAlignment.LEFT)
                assertNull(item.taskAt(item.toWorld(Vec2(item.x+8f,box.center.y))))
            val end=layout.runs.first().let { it.x+it.paint.measureText(it.value) }
            when(item.alignment) {
                TextAlignment.LEFT -> assertEquals(item.x+item.cardInset+1.6f,box.l,.001f)
                TextAlignment.CENTER -> assertEquals(item.frame.center.x,(box.l-1.6f+end)/2,.001f)
                TextAlignment.RIGHT -> assertEquals(item.frame.r-item.cardInset,end,.001f)
            }
        }
    }

    @Test fun unstyledV1TasksKeepTheirOriginalOriginBaselineAndWrapWidth() {
        val plain = cards.first().copy(markdownText="- [ ] WWWW",fill=NoteFill.TRANSPARENT,border=false)
        val advance = RichLayout(plain).runs.single().paint.measureText("WW")
        val item = plain.copy(frame=Bounds(30f,10f,30f+25.6f+advance+.5f,140f))
        val layout = RichLayout(item)
        assertEquals(0f,item.cardInset,0f)
        assertEquals(listOf("WW","WW"),layout.runs.map { it.value })
        assertEquals(listOf(30f,57f),layout.runs.map { it.baseline })
        for (run in layout.runs) assertEquals(55.6f,run.x,.001f)
        val marker = layout.markers.single().box
        assertEquals(31.6f,marker.l,.001f)
        assertEquals(14.8f,marker.t,.001f)
        assertEquals(0,item.taskAt(marker.center))
    }

    @Test fun narrowCardsYieldPaddingBeforeTruncatingATaskOrWrappingOffTheBottom() {
        for (card in cards) for (content in listOf("W","Study")) {
            val sample = card.copy(markdownText="- [ ] $content",rotation=.62f)
            val advance = RichLayout(sample).runs.single().paint.measureText(content)
            val tight = sample.copy(frame=Bounds(10f,8f,10f+25.6f+advance+4f,39f))
            val layout = RichLayout(tight)
            assertEquals(content,layout.runs.single().value)
            val run = layout.runs.single()
            val box = layout.markers.single().box
            assertTrue(box.l > tight.x+tight.borderWidth)
            assertTrue("last glyph must fit inside the edge",run.x+advance <= tight.frame.r-tight.borderWidth)
            assertTrue(run.baseline+run.paint.descent() <= tight.frame.b-tight.borderWidth)
            assertEquals(0,tight.taskAt(tight.toWorld(box.center)))
        }
    }

    @Test fun styledCardsReserveVerticalRoomForTheActualLastDescender() {
        for (card in cards) for (style in listOf(card,card.copy(border=false),card.copy(fill=NoteFill.TRANSPARENT))) {
            val sample = style.copy(markdownText="Study\nStudy")
            val descent = RichLayout(sample).runs.last().paint.descent()
            val item = sample.copy(frame=Bounds(20f,10f,220f,10f+47f+descent+4f))
            val lines = RichLayout(item).runs
            assertEquals(listOf("Study","Study"),lines.map { it.value })
            assertTrue(lines.first().baseline > item.y+item.fontSize)
            assertTrue(lines.last().baseline+descent <= item.frame.b-1.2f)
            assertTrue(lines.all { it.x > item.x+1.2f && it.x+it.paint.measureText(it.value) < item.frame.r-1.2f })
        }
    }

    private fun verifyCardPixels(pixel: (Int,Int)->Int) {
        for (card in cards) {
            val y = card.y.toInt()
            assertEquals(card.fill.color(),pixel(52,y+66))
            assertTrue(Color.red(pixel(24,y+42))<155)
            val start = when(card.alignment) {
                TextAlignment.LEFT -> 25..132
                TextAlignment.CENTER -> 135..254
                TextAlignment.RIGHT -> 247..358
            }
            val ink = (y+3..y+53).sumOf { v -> start.count { Color.red(pixel(it,v))<90 } }
            assertTrue("missing glyphs in ${card.alignment}: $ink",ink>260)
            // Check the actual PNG and all four PDF rasters, including the edges of both rows.
            for (row in listOf(y+3..y+31,y+32..y+61)) {
                val columns = (25..358).filter { x -> row.any { v -> Color.red(pixel(x,v)) < 90 } }
                assertTrue("ink touching the frame in ${card.alignment}",columns.first() >= 29 && columns.last() <= 354)
            }
            for (v in (y+1..y+4)+(y+71..y+74)) {
                assertFalse((25..358).any { x -> Color.red(pixel(x,v)) < 90 })
            }
            val marker=RichLayout(card).markers.first().box
            val edge=marker.l.roundToInt()
            assertTrue((edge-1..edge+1).any { Color.red(pixel(it,marker.center.y.toInt())) < 155 })
        }
    }

    @Test fun fourPageRotationsKeepVectorTextFillsEdgesAndEncodedSourceStreams() = runBlocking {
        val source=dir.resolve("study-source.pdf")
        val result=dir.resolve("study-rotations.pdf")
        PDDocument().use { doc ->
            repeat(4) { index ->
                val p=PDPage(PDRectangle(540f,540f)).apply {
                    rotation=index*90
                    cropBox=if (index%2==0) PDRectangle(15f,25f,384f,300f) else PDRectangle(15f,25f,300f,384f)
                }
                doc.addPage(p)
                PDPageContentStream(doc,p).use {
                    it.setNonStrokingColor(.1f,.3f,.9f)
                    it.addRect(15f,25f,14f,14f)
                    it.fill()
                }
            }
            doc.save(source)
        }
        val original=source.readBytes()
        val plan=DocumentPagePlan(List(4) { note.copy(pageId="r$it",sourcePdfPageIndex=it) })
        VectorExport.write(source,plan,result,{ page.copy(pageId=it.pageId) })
        assertArrayEquals(original,source.readBytes())
        PDDocument.load(source).use { prior ->
            PDDocument.load(result).use { after ->
                for (i in 0..3) {
                    val raw=prior.getPage(i).contentStreams.next().cosObject.createRawInputStream().use { it.readBytes() }
                    val p=after.getPage(i)
                    assertEquals(i*90,p.rotation)
                    assertTrue(p.contentStreams.asSequence().any { stream ->
                        stream.cosObject.createRawInputStream().use { it.readBytes() }.contentEquals(raw)
                    })
                    assertFalse(p.resources.xObjectNames.iterator().hasNext())
                    val content=p.resources.propertiesNames.map { p.resources.getProperties(it).cosObject.getString(COSName.ACTUAL_TEXT) }
                    assertEquals(3,content.count { it=="Study" })
                }
            }
        }
        DesktopPdf.load(result).use { doc ->
            val renderer=DesktopRenderer(doc)
            for (i in 0..3) {
                val pixels=renderer.renderImage(i,2f)
                ImageIO.write(pixels,"png",dir.resolve("rotation-${i*90}.png"))
                assertEquals(768,pixels.width)
                assertEquals(600,pixels.height)
                verifyCardPixels { x,y -> pixels.getRGB(x*2+1,y*2+1) }
            }
        }
    }

    @Test fun colorFilteredDisplayDoesNotTintPngOrChangeVectorOutput() = runBlocking {
        val plan=DocumentPagePlan(listOf(note))
        suspend fun render(label: String): Pair<ByteArray,ByteArray> {
            val png=dir.resolve("$label.png")
            val pdf=dir.resolve("$label.pdf")
            PngExport.write(null,plan,png,{page})
            VectorExport.write(null,plan,pdf,{page})
            val stream=PDDocument.load(pdf).use { it.getPage(0).contentStreams.asSequence().last().toByteArray() }
            return png.readBytes() to stream
        }
        val before=render("original")
        val image=BitmapFactory.decodeByteArray(before.first,0,before.first.size)
        val scale=image.width/384
        verifyCardPixels { x,y -> image.getPixel(x*scale+scale/2,y*scale+scale/2) }
        val display=Bitmap.createBitmap(384,300,Bitmap.Config.ARGB_8888)
        Canvas(display).drawBitmap(image,null,Rect(0,0,384,300),
            Paint().apply { colorFilter=ColorMatrixColorFilter(pdfNightMatrix()) })
        assertNotEquals(cards.first().fill.color(),display.getPixel(48,80))
        val after=render("after-display")
        assertArrayEquals(before.first,after.first)
        assertArrayEquals(before.second,after.second)
    }
}
