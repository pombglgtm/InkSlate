package com.inkslate.notes

import android.graphics.*
import com.inkslate.canvas.*
import com.inkslate.pdf.*
import com.tom_roush.pdfbox.pdmodel.*
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33],application=InkApplication::class,shadows=[SoftwarePdf::class,SoftwarePage::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PdfNightHandoffTest {
    private val dir = File("../build/reports/polish-w2/pdf-lookup/samples").apply { mkdirs() }

    private class Monitor(bitmap: Bitmap) : Canvas(bitmap) {
        val filters = mutableListOf<ColorFilter?>()
        override fun drawBitmap(bitmap: Bitmap,src: Rect?,dst: RectF,paint: Paint?) {
            filters.add(paint?.colorFilter)
            super.drawBitmap(bitmap,src,dst,paint)
        }
        override fun drawBitmap(bitmap: Bitmap,src: Rect?,dst: Rect,paint: Paint?) {
            filters.add(paint?.colorFilter)
            super.drawBitmap(bitmap,src,dst,paint)
        }
    }

    private fun firstDifference(live: Bitmap, snapshot: Bitmap): String {
        val a = IntArray(live.width)
        val b = IntArray(snapshot.width)
        for (y in 0 until live.height) {
            live.getPixels(a,0,a.size,0,y,a.size,1)
            snapshot.getPixels(b,0,b.size,0,y,b.size,1)
            val x = a.indices.firstOrNull { a[it]!=b[it] } ?: continue
            return "($x,$y) live=${Integer.toHexString(a[x])} veil=${Integer.toHexString(b[x])}"
        }
        return "same ARGB values, different bitmap layout"
    }

    @Test fun thumbnailWholePartialAndCompletePatchesHaveOneFilterAndNoOddSeam() = runBlocking {
        val source = dir.resolve("bands.pdf")
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle(700f,500f))
            doc.addPage(page)
            PDPageContentStream(doc,page).use { pen ->
                for ((i,c) in listOf(Color.BLACK,Color.RED,Color.BLUE).withIndex()) {
                    pen.setNonStrokingColor(Color.red(c)/255f,Color.green(c)/255f,Color.blue(c)/255f)
                    pen.addRect(0f,330f-i*140f,700f,100f)
                    pen.fill()
                }
            }
            doc.save(source)
        }
        val pane = DocumentPaneSession("test",PageScene("p",700f,500f))
        val tr = ViewportTransform(2f,Vec2(-10.375f,-6.625f))
        val w = 1281
        val h = 901
        val painter = InkRenderer(failed={ _,e -> throw e })
        val veil = ResizeVeil(RuntimeEnvironment.getApplication()).apply { layout(0,0,w,h) }
        PdfTiles(source,PdfMemory(256,Long.MAX_VALUE)).use { pdf ->
            val keys = pdf.plan(listOf(PdfViewport(0,700f,500f,tr)),w,h)
            val patches = keys.filterNot { it.preview }
            assertEquals(5,patches.map { it.x }.distinct().size)
            assertEquals(3,patches.map { it.y }.distinct().size)
            assertEquals(15,patches.size)
            val view = PdfViewport(0,700f,500f,tr)
            val edges = patches.map { it.destination(view).l.toInt() }.distinct().flatMap { it-2..it+2 }
                .filter { it in 0 until w }
            val sheet = Sheet(pane,tr,700f,500f,PageTemplate.BLANK,null,false,pdf,keys)
            val thumb = pdf.thumbnail(0,210,150)
            val stamp = thumb.generationId
            val expected = mutableMapOf<PdfNight,List<Int>>()
            for ((stage,toLoad) in listOf("thumb" to emptyList(),"preview" to keys.take(1),
                    "partial" to patches.take(1),"complete" to patches)) {
                pdf.load(toLoad) {}
                if (stage=="thumb") assertSame(thumb,pdf.drawable(keys.first())?.second)
                for (mode in PdfNight.entries) {
                    val frame = Frame(listOf(sheet),true,0,mode)
                    val image = Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888)
                    val monitor = Monitor(image)
                    painter.drawScene(monitor,w,h,frame)
                    val runtime = Runtime.getRuntime()
                    val available = runtime.maxMemory()-runtime.totalMemory()+runtime.freeMemory()
                    veil.cover(frame,w,h,0,0)
                    val snapshot = veil.snapshot
                    println("HANDOFF stage=$stage mode=$mode initialRoom=$available reserve=${12L*w*h} captured=${snapshot!=null}")
                    assertNotNull("$mode $stage missing snapshot, available=$available",snapshot)
                    if (!image.sameAs(snapshot)) fail("$mode $stage ${firstDifference(image,checkNotNull(snapshot))}")
                    veil.clear()
                    val colors = listOf(40,200,500,780).map { y ->
                        val expectedPixel = image.getPixel(315,y)
                        for (x in listOf(0,638,639,640,641,642,1279,1280)+edges)
                            assertEquals("$mode $stage x=$x y=$y",expectedPixel,image.getPixel(x,y))
                        expectedPixel
                    }
                    // Also sweep the horizontal ownership boundary through the paper gap.
                    for (y in 638..642) for (x in listOf(5,639,640,641,1279,1280))
                        assertEquals(colors.first(),image.getPixel(x,y))
                    assertEquals(4,colors.distinct().size)
                    if (mode==PdfNight.SMART) assertEquals(NIGHT_PAPER,colors.first())
                    else assertEquals(listOf(0xffd6d7d9.toInt(),0xff010204.toInt(),
                        0xffd60204.toInt(),0xff0102d9.toInt()),colors)
                    if (stage=="thumb") expected[mode]=colors
                    assertEquals(expected[mode],colors)
                    assertEquals(when(stage) { "partial" -> 2; "complete" -> patches.size; else -> 1 },monitor.filters.size)
                    dir.resolve("$mode-$stage.png").outputStream().use {
                        assertTrue(image.compress(Bitmap.CompressFormat.PNG,100,it))
                    }
                    println("NIGHT mode=$mode stage=$stage draws=${monitor.filters.size} colors=$colors")
                    assertTrue(monitor.filters.first() is ColorMatrixColorFilter)
                    assertTrue(monitor.filters.all { it===monitor.filters.first() })
                    assertEquals(stamp,thumb.generationId)
                    assertFalse(thumb.isRecycled)
                }
            }
        }
    }
}
