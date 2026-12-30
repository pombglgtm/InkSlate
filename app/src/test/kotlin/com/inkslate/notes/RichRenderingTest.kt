package com.inkslate.notes

import android.app.Application
import android.graphics.*
import android.os.Looper
import com.inkslate.canvas.*
import com.inkslate.storage.ImageAssets
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33],application=Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RichRenderingTest {
    private val dir = File("../build/reports/m3/samples",System.getProperty("inkslate.samples") ?: "local")
        .apply { mkdirs() }
    private val root get() = RuntimeEnvironment.getApplication().filesDir
    private val assets = ImageAssets(root,"d")
    private fun image(): ByteArray {
        val b = Bitmap.createBitmap(420,420,Bitmap.Config.ARGB_8888)
        b.eraseColor(Color.BLUE)
        Canvas(b).drawRect(210f,0f,420f,420f,Paint().apply { color=Color.GREEN })
        return ByteArrayOutputStream().use { assertTrue(b.compress(Bitmap.CompressFormat.PNG,100,it)); it.toByteArray() }
    }

    private fun Bitmap.save(name: String) {
        File(dir,name).outputStream().use { assertTrue(compress(Bitmap.CompressFormat.PNG,100,it)) }
    }
    private fun await(condition: () -> Boolean) {
        val limit = System.nanoTime()+TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.nanoTime()>limit) fail("image decode timeout")
            Thread.yield()
        }
    }

    @Test fun visibleImageSurvivesIdenticalAndSplitBudgetsAndOrdinaryDrawSkipsClipPath() {
        val saved = runBlocking { assets.import { image().inputStream() } }
        SceneImages(assets) {}.use { cache ->
            cache.plan("main",mapOf(saved.name to 100))
            await { cache.get(saved.name) != null }
            val first = cache.get(saved.name)!!
            val item = ImageElement("i",Bounds(0f,0f,100f,100f),-1,1,saved.name)
            var clips = 0
            val canvas = object : Canvas(Bitmap.createBitmap(120,120,Bitmap.Config.ARGB_8888)) {
                override fun clipPath(path: android.graphics.Path): Boolean { clips++; return super.clipPath(path) }
            }
            com.inkslate.pdf.RichDrawing.image(canvas,item,first)
            cache.budget(1)
            println("ordinary clips=$clips sameBudgetRetained=${cache.get(saved.name) === first}")
            assertSame(first,cache.get(saved.name))
            cache.budget(2)
            assertSame(first,cache.get(saved.name))
            assertEquals(0,clips)
            com.inkslate.pdf.RichDrawing.image(canvas,item.copy(cropRect=Bounds(.1f,.2f,.6f,.7f)),first)
            assertEquals(1,clips)
        }
    }

    @Test fun failedAssetRetriesAreBoundedAndUseBothWindowsWithoutRecycling() {
        val states = mutableListOf<Boolean>()
        val cache = SceneImages(assets,states::add)
        val name = "missing.png"
        cache.plan("upper",mapOf(name to 100))
        await { states.isNotEmpty() }
        assertEquals(listOf(true),states)
        repeat(10) { cache.plan("upper",mapOf(name to 100)) }
        val file = File(root,"documents/d/assets/$name")
        file.parentFile!!.mkdirs()
        file.writeBytes(image())
        cache.retry()
        await { states.size >= 2 }
        assertEquals(listOf(true,false),states)
        val small = cache.get(name)!!
        assertEquals(128,small.width)
        cache.plan("dock",mapOf(name to 400))
        await { cache.get(name)?.width == 420 }
        val large = cache.get(name)!!
        cache.release("dock")
        await { cache.get(name)?.width == 128 }
        cache.close()
        cache.plan("upper",mapOf(name to 400))
        assertNull(cache.get(name))
        assertEquals(Color.BLUE,small.getPixel(5,5))
        assertEquals(Color.GREEN,large.getPixel(390,390))
    }

    @Test fun visibleImageStaysAvailableThroughBlockedDecodeAndIsReleasedWhenTabHides() {
        val started = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val results = mutableListOf<Boolean>()
        val calls = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val cache = SceneImages({ _,edge ->
            calls.add(edge)
            if (edge == 512) {
                started.countDown()
                check(resume.await(8,TimeUnit.SECONDS))
            }
            if (edge > 512) throw java.io.IOException("synthetic failure")
            Bitmap.createBitmap(edge,edge,Bitmap.Config.ARGB_8888)
        },results::add)
        cache.use {
            cache.plan("owner",mapOf("img" to 100))
            await { results.size == 1 }
            val first = cache.get("img")!!
            cache.plan("owner",mapOf("img" to 400))
            try {
                await { started.count == 0L }
                repeat(120) {
                    cache.budget(if (it < 60) 1 else 2)
                    cache.plan("owner",mapOf("img" to 400))
                    assertSame(first,cache.get("img"))
                }
            } finally { resume.countDown() }
            await { results.size == 2 }
            val second = cache.get("img")!!
            assertEquals(512,second.width)
            assertEquals(listOf(128,512),calls)
            cache.plan("owner",mapOf("img" to 900))
            await { results.size == 3 }
            assertEquals(listOf(false,false,true),results)
            assertSame(second,cache.get("img"))
            cache.budget(0)
            cache.plan("stale",mapOf("img" to 400))
            assertNull(cache.get("img"))
            assertFalse(first.isRecycled || second.isRecycled)
            cache.budget(1)
            cache.plan("owner",mapOf("img" to 100))
            await { results.size == 4 }
            assertEquals(listOf(128,512,1024,128),calls)
        }
    }

    private val paper = 0xfffffefa.toInt()
    private val page = PageScene("p",600f,400f)
    private val renderer = InkRenderer(failed={ step,e -> throw AssertionError(step,e) })
    private fun draw(sheet: Sheet,dark: Boolean = false): Bitmap {
        val target = Bitmap.createBitmap(600,400,Bitmap.Config.ARGB_8888)
        renderer.frame = Frame(listOf(sheet),dark,1)
        renderer.onDrawMultiBufferedLayer(Canvas(target),600,400,emptyList())
        return target
    }

    @Test fun negativeWorldUsesRealImageMasksInkOrderMarkdownAndDarkPresentation() {
        val asset = runBlocking { assets.import { image().inputStream() } }
        SceneImages(assets,{ assertFalse(it) }).use { cache ->
            cache.plan("main",mapOf(asset.name to 350))
            await { cache.get(asset.name)!=null }
            val pane = DocumentPaneSession("d",page)
            val origin = Vec2(-50000f,-48000f)
            val sheet = Sheet(pane,ViewportTransform(offset=origin*(-1f)),600f,400f,PageTemplate.BLANK,
                null,false,infinite=true,images=cache)
            val text = TextElement("md",Bounds(15f,18f,570f,155f).move(origin),
                Color.BLACK,0,"# 中文 InkSlate\n- [x] **完成** task\n- [ ] *继续* reading",fontSize=27f)
            val image = ImageElement("rect",Bounds(20f,180f,220f,380f).move(origin),-1,1,asset.name,
                cropRect=Bounds(.25f,.25f,.75f,.75f))
            val tri = image.copy(id="triangle",frame=image.frame.move(Vec2(270f,0f)),zIndex=2,
                rotation=(Math.PI/2).toFloat(),cropRect=null,
                cropPolygon=listOf(Vec2(0f,0f),Vec2(1f,0f),Vec2(0f,1f)))
            val line = ShapeGeometry(ShapeKind.LINE,listOf(Vec2(15f,172f)+origin,Vec2(585f,172f)+origin))
                .element("dashed",Preset(BrushType.DASHED,Color.RED,5f),1f,3)
            val dot = StrokeElement("dot",BrushType.BALLPOINT,Color.MAGENTA,22f,1f,
                listOf(StrokePoint(origin.x+130f,origin.y+280f,1f,0f,0f,1)),4)
            for (element in listOf(dot,image,line,text,tri)) pane.add(element)
            val b = draw(sheet)
            b.save("board-live.png")
            assertEquals(paper,b.getPixel(40,280))
            assertEquals(Color.BLUE,b.getPixel(85,280))
            assertEquals(Color.GREEN,b.getPixel(150,280))
            assertEquals(Color.MAGENTA,b.getPixel(130,280))
            assertEquals(Color.BLUE,b.getPixel(460,210))
            assertEquals(Color.GREEN,b.getPixel(460,310))
            assertEquals(paper,b.getPixel(320,310))
            val dash = (20..570).map { x -> Color.green(b.getPixel(x,172))<50 }
            assertTrue(dash.zipWithNext().count { it.first != it.second }>20)
            assertTrue((18..136).count { y -> (15..290).any { x -> b.getPixel(x,y)==Color.BLACK } }>65)
            val dark = draw(sheet,true)
            dark.save("board-dark.png")
            assertTrue((18..136).count { y -> (15..290).any { x -> Color.red(dark.getPixel(x,y))>=145 } }>65)
            assertEquals(Color.BLACK,(pane.element("md") as TextElement).colorArgb)
            assertEquals(Color.BLUE,cache.get(asset.name)!!.getPixel(5,5))
            pane.selectOnly(dot.id)
            pane.reorder(LayerStep.BACK)
            assertEquals(Color.GREEN,draw(sheet).getPixel(130,280))
            pane.undo()
            assertTrue(b.sameAs(draw(sheet)))
            val grid = draw(sheet.copy(template=PageTemplate.GRID))
            assertTrue((0..599).count { x -> grid.getPixel(x,395)!=paper }>12)
        }
    }

    @Test fun liveDashPatternClearsTheEntirePredictionOnHoldAndMatchesCommittedPixels() {
        val pane = DocumentPaneSession("d",page)
        pane.tools = PenBox(preset=Preset(BrushType.DASHED,Color.BLACK,5f))
        val canvas = Bitmap.createBitmap(600,400,Bitmap.Config.ARGB_8888)
        val front = Canvas(canvas)
        val view = ViewportTransform()
        renderer.front.begin(1)
        val stroke = InkGesture(pane,Tool.INK,Vec2(50f,180f),1f,1f)
        fun sample(i: Int,y: Float = 180f) = StrokePoint(50f+i*5f,y,.6f,0f,0f,i+1L)
        fun packet(next: StrokePoint?) {
            renderer.onDrawFrontBufferedLayer(front,600,400,
                Segment(1,view,600f,400f,stroke.preview(next),false))
        }
        repeat(101) { i ->
            stroke.append(sample(i))
            if (i%5==0) packet(sample(i+1,220f))
        }
        fun forecast() = (185..220).any { y -> (545..560).any { x -> Color.alpha(canvas.getPixel(x,y))>0 } }
        assertTrue(forecast())
        assertTrue(stroke.hold())
        renderer.front.end()
        // AndroidX cancel removes the entire front buffer. Render the next frame on the View.
        canvas.eraseColor(Color.TRANSPARENT)
        PagePainter().drawPreview(front,600,400,Segment(1,view,600f,400f,stroke.preview(null),false))
        assertFalse(forecast())
        val live = (0..599).map { x -> Color.alpha(canvas.getPixel(x,180))>127 }
        assertTrue(live.zipWithNext().count { it.first!=it.second }>20)
        assertTrue(stroke.finish())
        val done = draw(Sheet(pane,view,600f,400f,PageTemplate.BLANK,null,false))
        val final = (0..599).map { x -> Color.red(done.getPixel(x,180))<128 }
        assertEquals(live,final)
        assertEquals(BrushType.DASHED,(pane.scene.elements.single() as ShapeElement).brushType)
    }
}
