package com.inkslate.notes

import android.graphics.*
import com.inkslate.canvas.*
import com.inkslate.pdf.*
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = InkApplication::class, shadows = [SoftwarePdf::class, SoftwarePage::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PdfRasterTest {
    private val dir = File("../build/reports/m2/clarity").apply { mkdirs() }
    private val paper = Vec2(595f, 842f)
    private val window = Vec2(2800f, 1800f)
    private val fit = PageLayout(window, paper, 24f, true, 0).fit(0)

    private fun chart(name: String, neighbours: Int = 0, mark: Float = 220f): File {
        val file = File(dir, name)
        PDDocument().use { pdf ->
            repeat(neighbours) { pdf.addPage(PDPage(PDRectangle(paper.x,paper.y))) }
            val page = PDPage(PDRectangle(paper.x, paper.y))
            pdf.addPage(page)
            PDPageContentStream(pdf, page).use {
                it.beginText()
                it.setFont(PDType1Font.HELVETICA, 5f)
                it.newLineAtOffset(196f, 802f)
                it.showText("InkSlate 5 pt  0 1 2 3 4 5 6 7 8 9")
                it.endText()
                repeat(160) { n -> it.addRect(196f + n * .5f, 777f, .25f, 10f) }
                it.addRect(0f, 739f, paper.x, 1.5f)
                it.addRect(299f, 0f, 1.5f, paper.y)
                it.fill()
                it.setNonStrokingColor(1f, 0f, 0f)
                it.addRect(mark-2f, 756f, 4f, 4f)
                it.fill()
            }
            repeat(neighbours) { pdf.addPage(PDPage(PDRectangle(paper.x,paper.y))) }
            pdf.save(file)
        }
        return file
    }

    private class Monitor(bitmap: Bitmap) : Canvas(bitmap) {
        val draws = mutableListOf<String>()
        override fun drawBitmap(bitmap: Bitmap, src: Rect?, dst: Rect, paint: Paint?) {
            draws.add(listOf(bitmap.width,bitmap.height,dst.left,dst.top,dst.right,dst.bottom,
                paint?.isFilterBitmap).joinToString(","))
            super.drawBitmap(bitmap, src, dst, paint)
        }
        override fun drawBitmap(bitmap: Bitmap, src: Rect?, dst: RectF, paint: Paint?) {
            draws.add(listOf(bitmap.width,bitmap.height,dst.left,dst.top,dst.right,dst.bottom,
                paint?.isFilterBitmap).joinToString(","))
            super.drawBitmap(bitmap,src,dst,paint)
        }
    }

    private val memory = PdfMemory(512, 512L shl 20)
    private fun keys(pdf: PdfTiles, tr: ViewportTransform = fit, size: Vec2 = window) =
        pdf.plan(listOf(PdfViewport(0,paper.x,paper.y,tr)),size.x.toInt(),size.y.toInt())

    @Test fun actualMatricesAndResidentBytesMatchThePlanAcrossFullScreensAndTwoOrThreePages() {
        val rows = mutableListOf("id,count,keys,previewBytes,patchBytes,cachedPreviews,cachedPatches,thumbBytes,transientMax,renders,pageOpens")
        val matrices = mutableListOf("id,page,srcW,srcH,sx,sy,dx,dy,allocation")
        PdfTiles(chart("scroll.pdf",2),memory).use { pdf ->
            val handle = pdf.software()
            pdf.setQuality(PdfQuality.ULTRA)
            for (reading in readings().filter { it.mode == "portrait" ||
                (it.mode in listOf("seam","width") && it.zoom == 2) }) {
                val views = reading.pages.sortedBy { kotlin.math.abs(it.index-2) }
                    .map { PdfViewport(it.index,it.paper.x,it.paper.y,it.tr) }
                val keys = pdf.plan(views,reading.window.x.toInt(),reading.window.y.toInt())
                val missing = keys.sortedByDescending { it.preview }.filter { pdf.peek(it) == null }
                val pending = missing.iterator()
                val opened = handle.openings
                var largest = 0
                handle.beforeRender = { page, bitmap, matrix ->
                    val key = pending.next()
                    assertEquals(key.page,page)
                    assertEquals(key.width,bitmap.width)
                    assertEquals(key.height,bitmap.height)
                    assertEquals(key.bytes,bitmap.allocationByteCount.toLong())
                    largest = maxOf(largest,bitmap.allocationByteCount)
                    if (!key.preview) {
                        val v = FloatArray(9)
                        matrix.getValues(v)
                        val view = views.first { it.page == page }
                        val d = key.destination(view)
                        val tr = view.transform
                        assertEquals(key.fullWidth/view.width,v[0],.000001f)
                        assertEquals(key.fullHeight/view.height,v[4],.000001f)
                        assertTrue(v[0]/tr.scale>=2f && v[4]/tr.scale>=2f)
                        assertEquals((key.padLeft-key.x).toFloat(),v[2],0f)
                        assertEquals((key.padTop-key.y).toFloat(),v[5],0f)
                        assertEquals(tr.offset.x,d.l+(v[2]-key.padLeft)*tr.scale/v[0],.002f)
                        assertEquals(tr.offset.y,d.t+(v[5]-key.padTop)*tr.scale/v[4],.002f)
                        matrices += listOf(reading.id,page,bitmap.width,bitmap.height,v[0],v[4],v[2],v[5],
                            bitmap.allocationByteCount).joinToString(",")
                    }
                }
                runBlocking {
                    pdf.load(keys.filter { it.preview }) {}
                    pdf.load(keys.filterNot { it.preview }) {}
                }
                assertFalse(pending.hasNext())
                val runs = keys.filterIndexed { i,k -> i==0 || keys[i-1].page!=k.page || keys[i-1].preview!=k.preview }
                assertEquals("one open per uncached centre-ordered run",
                    runs.indices.count { i -> keys.subList(keys.indexOf(runs[i]),
                        runs.getOrNull(i+1)?.let(keys::indexOf) ?: keys.size).any { it in missing } },handle.openings-opened)
                assertTrue("neighbours must never displace a required block",keys.all { pdf.peek(it) != null })
                assertTrue(pdf.cached("previews") <= memory.previews)
                assertTrue(pdf.cached("detail") <= memory.detail)
                assertTrue(pdf.cached("thumbs") <= memory.thumbnails)
                assertTrue(largest <= memory.inFlight)
                verifyScrollFrame(pdf, reading, keys)
                rows += listOf(reading.id,views.size,keys.size,keys.filter { it.preview }.sumOf { it.bytes },
                    keys.filterNot { it.preview }.sumOf { it.bytes },pdf.cached("previews"),pdf.cached("detail"),
                    pdf.cached("thumbs"),largest,missing.size,handle.openings-opened).joinToString(",")
            }
        }
        assertEquals(7,rows.size)
        File(dir,"resident.csv").writeText(rows.joinToString("\n"))
        File(dir,"matrices.csv").writeText(matrices.joinToString("\n"))
    }

    private fun verifyScrollFrame(pdf: PdfTiles, reading: Reading, keys: List<PdfTileKey>) {
        val w = reading.window.x.toInt()
        val h = reading.window.y.toInt()
        val output = Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888)
        val canvas = Monitor(output)
        val renderer = InkRenderer(failed = { _, e -> throw e })
        renderer.frame = Frame(reading.pages.map { (i, size, tr) ->
            Sheet(DocumentPaneSession("scroll",PageScene("p$i",size.x,size.y)),tr,size.x,size.y,
                PageTemplate.BLANK,null,false,pdf,keys.filter { it.page == i })
        },false,1)
        renderer.onDrawMultiBufferedLayer(canvas,w,h,emptyList())
        assertEquals(keys.count { !it.preview },canvas.draws.size)
        val line = reading.main.tr.screen(Vec2(299.75f,102.25f))
        assertEquals(Color.BLACK,output.getPixel(line.x.toInt(),line.y.toInt()))
        for (page in reading.pages) {
            val bounds = keys.filterNot { it.preview }.filter { it.page == page.index }
            val view = PdfViewport(page.index,page.paper.x,page.paper.y,page.tr)
            val coverage = bounds.map { it.owned(view,reading.window) }
            val y = (coverage.minOf { it.top } + coverage.maxOf { it.bottom }) / 2
            assertEquals(if (page.index == 2) Color.BLACK else Color.WHITE, output.getPixel(line.x.toInt(),y))
            if (page.index < 2) assertEquals(0xffe4eaed.toInt(),output.getPixel(w/2,coverage.maxOf { it.bottom }+5))
        }
        File(dir,"screen-${reading.id}.png").outputStream().use { output.compress(Bitmap.CompressFormat.PNG,100,it) }
    }

    @Test fun aNewPreviewSizeKeepsTheSamePageVisibleDuringScrollWithoutSuppressingTheUpgrade() {
        val reading = readings().single { it.id == "1800-2800-portrait-1" }
        val views = reading.pages.sortedBy { kotlin.math.abs(it.index-2) }
            .map { PdfViewport(it.index,it.paper.x,it.paper.y,it.tr) }
        PdfTiles(chart("preview.pdf",2),PdfMemory(256,512L shl 20)).use { pdf ->
            // Restore normal resolution from a pressure preview. Entering a neighbouring
            // page alone must no longer change the whole-page key.
            assertTrue(pdf.reduceMemory())
            val single = pdf.plan(views.take(1),1800,2800).first()
            runBlocking { pdf.load(listOf(single)) {} }
            val original = requireNotNull(pdf.peek(single))
            pdf.setQuality(PdfQuality.ULTRA)
            val keys = pdf.plan(views,1800,2800)
            val next = keys.first()
            assertNotEquals(single.height,next.height)
            assertTrue(next.height > single.height)
            assertNull(pdf.peek(next))
            assertSame(original,pdf.drawable(next)?.second)
            assertNull(pdf.drawable(keys.first { it.page == 1 }))
            assertNull(pdf.drawable(keys.first { !it.preview }))
            val tr = reading.main.tr
            val output = Bitmap.createBitmap(1800,2800,Bitmap.Config.ARGB_8888)
            val monitor = Monitor(output)
            val renderer = InkRenderer(failed = { _, e -> throw e })
            val pane = DocumentPaneSession("d",PageScene("p",paper.x,paper.y))
            renderer.frame = Frame(listOf(Sheet(pane,tr,paper.x,paper.y,PageTemplate.BLANK,null,false,
                pdf,keys.filter { it.page == 2 })),false,1)
            renderer.onDrawMultiBufferedLayer(monitor,1800,2800,emptyList())
            val mark = tr.screen(Vec2(220f,84f))
            assertEquals(Color.RED,output.getPixel(mark.x.toInt(),mark.y.toInt()))
            assertTrue(monitor.draws.single().startsWith("${single.width},${single.height},"))
            runBlocking { pdf.load(listOf(next)) {} }
            assertSame(pdf.peek(next),pdf.drawable(next)?.second)
            assertEquals(next.height,requireNotNull(pdf.peek(next)).height)
            assertFalse(original.isRecycled)
        }
    }

    @Test fun cancellingBetweenBlocksClosesTheSingleOpenPageAndLeavesTheQueueUsable() = runBlocking {
        PdfTiles(chart("cancel.pdf"),memory).use { pdf ->
            val backend = pdf.software()
            val detail = keys(pdf).filterNot { it.preview }
            assertTrue(detail.size > 10)
            var renders = 0
            backend.beforeRender = { _, _, _ -> renders++ }
            val draw = launch(Dispatchers.IO) {
                val work = currentCoroutineContext().job
                pdf.load(detail) { work.cancel() }
            }
            withTimeout(5000) { draw.join() }
            assertTrue(draw.isCancelled)
            assertEquals(1,renders)
            assertEquals(1,detail.count { pdf.peek(it) != null })
            // The software backend rejects a second open until the first page is closed.
            assertEquals(64,withTimeout(5000) { pdf.thumbnail(0,64,90) }.width)
            val opens = backend.openings
            pdf.load(detail) {}
            assertEquals(opens+1,backend.openings)
            assertTrue(detail.all { pdf.peek(it) != null })
        }
    }

    @Test fun lateRasterCannotRepopulateAfterQualityRoundTripPanOrClose() = runBlocking {
        val pdf = PdfTiles(chart("late.pdf"),memory)
        val backend = pdf.software()
        fun narrow(x: Float) = keys(pdf,ViewportTransform(3f,Vec2(x,0f)),Vec2(400f,350f))
        suspend fun interrupted(keys: List<PdfTileKey>, change: () -> Unit) {
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            backend.beforeRender = { _,_,_ ->
                started.countDown()
                check(release.await(5,TimeUnit.SECONDS))
            }
            var notifications = 0
            val pending = async(Dispatchers.IO) { pdf.load(keys.filterNot { it.preview }) { notifications++ } }
            try {
                assertTrue(started.await(5,TimeUnit.SECONDS))
                change()
            } finally { release.countDown() }
            withTimeout(5000) { pending.await() }
            assertEquals(0,notifications)
            assertEquals(0L,pdf.cached("detail"))
        }
        pdf.use {
            val first = narrow(0f)
            pdf.load(first) {}
            val held = checkNotNull(pdf.peek(first.last()))
            pdf.setQuality(PdfQuality.STANDARD)
            assertEquals(0L,pdf.cached("detail"))
            assertFalse(held.isRecycled)
            val old = narrow(0f)
            interrupted(old) {
                pdf.setQuality(PdfQuality.ULTRA)
                pdf.setQuality(PdfQuality.STANDARD)
                assertNotEquals(old,narrow(0f))
            }
            // Retire the entire grid (including its ring), not just the floating-point origin.
            interrupted(narrow(0f)) { narrow(-1210.125f) }
            interrupted(narrow(-1210.125f)) { pdf.close() }
            withTimeout(5000) { while (!backend.closed) delay(5) }
            assertTrue(narrow(0f).isEmpty())
            assertFalse(held.isRecycled)
            assertEquals(0L,pdf.cached("previews"))
            assertEquals(0L,pdf.cached("thumbs"))
        }
    }

    @Test fun realInkAndHighlightedTextAlignAcrossAnOddSeamInBothThemesAndExportInOriginalColor() {
        // Place the registration mark on an actual page-grid boundary.
        val grid = memory.plan(listOf(PdfViewport(0,paper.x,paper.y,ViewportTransform(8f))),
            1281,901,PdfQuality.HIGH).first { !it.preview }
        val mark = (grid.fullWidth*220f/paper.x/512).roundToInt()*512*paper.x/grid.fullWidth
        val source = chart("registered.pdf",mark=mark)
        val original = source.readBytes()
        val size = Vec2(1281f,901f)
        val tr = ViewportTransform(8f,Vec2(640.375f-8f*mark,-165.375f))
        val center = tr.screen(Vec2(mark,84f)) // (640.375, 506.625), astride a block boundary.
        val pane = DocumentPaneSession("d",PageScene("p",paper.x,paper.y))
        val blue = 0xff154ad8.toInt()
        fun ink(pen: Preset, vararg points: Vec2) {
            pane.tools = PenBox(preset = pen)
            val gesture = InkGesture(pane,Tool.INK,points.first(),1f,tr.scale)
            points.forEachIndexed { i, p -> gesture.append(StrokePoint(p.x,p.y,.7f,0f,0f,100L+i)) }
            assertTrue(gesture.finish())
        }
        val log = mutableListOf("theme,redX,redY,inkX,inkY,darkTextPixels,highlightPixels")
        PdfTiles(source,memory).use { pdf ->
            val keys = keys(pdf,tr,size)
            runBlocking { pdf.load(keys) {} }
            val viewport = PdfViewport(0,paper.x,paper.y,tr)
            assertTrue(keys.filterNot { it.preview }.any { it.owned(viewport,size).left == 640 })
            val originals = keys.map { checkNotNull(pdf.peek(it)) to pdf.peek(it)!!.generationId }
            val renderer = InkRenderer(failed = { _, e -> throw e })
            fun draw(dark: Boolean, name: String): Bitmap {
                val image = Bitmap.createBitmap(size.x.toInt(),size.y.toInt(),Bitmap.Config.ARGB_8888)
                val sheet = Sheet(pane,tr,paper.x,paper.y,PageTemplate.BLANK,null,false,pdf,keys)
                // Preserve the original dim-overlay pixel and ink checks independently of the default.
                renderer.frame = Frame(listOf(sheet),dark,pane.scene.elements.size,PdfNight.DIM)
                renderer.onDrawMultiBufferedLayer(Canvas(image),image.width,image.height,emptyList())
                File(dir,"$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG,100,it) }
                return image
            }
            // Weight anti-aliased edge pixels by chroma. A fixed RGB threshold counts a
            // different set of partially covered pixels when the paper is dimmed.
            fun centroid(image: Bitmap, signal: (Int) -> Int): Vec2 {
                var n = 0.0
                var xSum = 0.0
                var ySum = 0.0
                for (y in 480..530) for (x in 614..665) {
                    val weight = signal(image.getPixel(x,y)).coerceAtLeast(0)
                    xSum += (x+.5)*weight
                    ySum += (y+.5)*weight
                    n += weight
                }
                assertTrue(n > 40*180)
                return Vec2((xSum/n).toFloat(),(ySum/n).toFloat())
            }
            val plain = draw(false,"paper")
            val dim = draw(true,"paper-dark")
            assertTrue(Color.red(dim.getPixel(20,20)) < Color.red(plain.getPixel(20,20)))
            ink(Preset(BrushType.BALLPOINT,blue,2f),Vec2(mark,84f))
            ink(Preset(BrushType.HIGHLIGHTER,Color.YELLOW,10f),Vec2(190f,38f),Vec2(292f,38f))
            val light = draw(false,"ink")
            val dark = draw(true,"ink-dark")
            for ((label, pair) in listOf("light" to (plain to light),"dark" to (dim to dark))) {
                val (background, overlay) = pair
                val red = centroid(background) { Color.red(it)-Color.green(it) }
                val written = centroid(overlay) { Color.blue(it)-Color.red(it)-4 }
                for (point in listOf(red,written)) {
                    assertEquals(center.x,point.x,.55f)
                    assertEquals(center.y,point.y,.55f)
                }
                assertTrue((written-red).length() < .75f)
                for (x in 639..641) assertEquals(blue,overlay.getPixel(x,506))
                var text = 0
                var tinted = 0
                for (y in 113..161) for (x in 445..1100) {
                    val src = background.getPixel(x,y)
                    val dst = overlay.getPixel(x,y)
                    if (Color.red(src)<10) {
                        assertTrue("black text must remain legible", Color.red(dst)<12 && Color.green(dst)<12)
                        text++
                    }
                    if (Color.blue(src)-Color.blue(dst) > 60) tinted++
                }
                assertTrue(text > 500 && tinted > 5000)
                log += listOf(label,red.x,red.y,written.x,written.y,text,tinted).joinToString(",")
            }
            assertTrue(light.sameAs(draw(false,"ink-restored")))
            originals.forEachIndexed { i, (bitmap,id) ->
                assertSame(bitmap,pdf.peek(keys[i]))
                assertEquals(id,bitmap.generationId)
            }
        }
        val vector = File(dir,"export.pdf")
        val png = File(dir,"export.png")
        val plan = DocumentPagePlan(listOf(PlannedPage("p",0,paper.x,paper.y)))
        runBlocking {
            VectorExport.write(source,plan,vector,{ pane.scene })
            PngExport.write(source,plan,png,{ pane.scene })
        }
        assertArrayEquals(original,source.readBytes())
        PDDocument.load(vector).use { document ->
            assertTrue(PDFTextStripper().getText(document).contains("InkSlate 5 pt"))
            val content = document.getPage(0).contents.bufferedReader(Charsets.US_ASCII).use { it.readText() }
            val colors = content.lineSequence().filter { it.endsWith(" RG") }.map { line ->
                val (r,g,b) = line.split(' ').take(3).map { (it.toFloat()*255).roundToInt() }
                Color.rgb(r,g,b)
            }.toList()
            assertEquals(listOf(Color.YELLOW,blue),colors.takeLast(2))
        }
        val image = BitmapFactory.decodeFile(png.absolutePath)
        assertEquals(Color.WHITE,image.getPixel(8,8))
        assertEquals(blue,image.getPixel((mark*image.width/paper.x).toInt(),(84*image.height/paper.y).toInt()))
        File(dir,"ink-alignment.csv").writeText(log.joinToString("\n"))
    }

    @Test fun exactPhysicalDrawsAreOpaqueFilteredOnlyWhenSamplingAndDoNotOverdrawPreviews() {
        PdfTiles(chart("chart.pdf"),memory).use { pdf ->
            val pane = DocumentPaneSession("test", PageScene("p", paper.x, paper.y))
            for (quality in PdfQuality.entries) {
                pdf.setQuality(quality)
                val keys = keys(pdf)
                runBlocking { pdf.load(keys) {} }
                assertTrue(keys.all { pdf.peek(it) != null })
                val output = Bitmap.createBitmap(window.x.toInt(),window.y.toInt(),Bitmap.Config.ARGB_8888)
                val target = Monitor(output)
                val renderer = InkRenderer(failed = { _, error -> throw error })
                val sheet = Sheet(pane,fit,paper.x,paper.y,PageTemplate.BLANK,null,false,pdf,keys)
                renderer.frame = Frame(listOf(sheet),false,1)
                renderer.onDrawMultiBufferedLayer(target,output.width,output.height, emptyList())
                File(dir,"$quality-draws.csv").writeText(target.draws.joinToString("\n"))
                File(dir,"$quality.png").outputStream().use { output.compress(Bitmap.CompressFormat.PNG,100,it) }
                val mark = fit.screen(Vec2(220f,84f))
                assertEquals(Color.RED,output.getPixel(mark.x.toInt(),mark.y.toInt()))
                val blocks = keys.filterNot { it.preview }
                assertEquals(blocks.size,target.draws.size)
                for ((i, patch) in blocks.withIndex()) {
                    val d = patch.destination(PdfViewport(0,paper.x,paper.y,fit))
                    val dx = (d.r-d.l)/patch.contentWidth
                    val dy = (d.b-d.t)/patch.contentHeight
                    val l = d.l-patch.padLeft*dx
                    val t = d.t-patch.padTop*dy
                    val r = d.r+(patch.width-patch.padLeft-patch.contentWidth)*dx
                    val b = d.b+(patch.height-patch.padTop-patch.contentHeight)*dy
                    assertEquals(listOf(patch.width,patch.height,l,t,r,b,true).joinToString(","),target.draws[i])
                }
                // Solid horizontal and vertical rules must cross every interior seam.
                for (x in 30 until 2770) assertEquals(Color.BLACK,output.getPixel(x,fit.screen(Vec2(0f,102.25f)).y.toInt()))
                for (y in 30 until 1770) assertEquals(Color.BLACK,output.getPixel(fit.screen(Vec2(299.75f,0f)).x.toInt(),y))
            }
        }
    }

    @Test fun fineRulesAcrossAnInteriorBoundaryMatchTheSameRulesInsideASingleBlock() {
        val size = Vec2(1281f,405f)
        val results = mutableListOf("quality,x0,x1,y0,y1,contrast,maxDelta")
        val pane = DocumentPaneSession("rules",PageScene("p",paper.x,paper.y))
        val source = chart("fine.pdf")
        val tr = ViewportTransform(4.25f,Vec2(-360.375f,-144.625f))
        val view = PdfViewport(0,paper.x,paper.y,tr)
        PdfTiles(source,memory).use { pdf ->
            for (quality in PdfQuality.entries) {
                pdf.setQuality(quality)
                val keys = keys(pdf,tr,size)
                val right = keys.first { !it.preview && it.destination(view).let { d ->
                    d.l in 500f..710f && d.t <= 95 && d.b >= 124
                } }
                val cx = right.destination(view).l.roundToInt()
                runBlocking { pdf.load(keys) {} }
                val seam = Bitmap.createBitmap(1281,405,Bitmap.Config.ARGB_8888)
                val renderer = InkRenderer(failed = { _, e -> throw e })
                renderer.frame = Frame(listOf(Sheet(pane,tr,paper.x,paper.y,PageTemplate.BLANK,null,false,
                    pdf,keys)),false,1)
                renderer.onDrawMultiBufferedLayer(Canvas(seam),1281,405,emptyList())
                // Independent single-region reference: render the same 512px boundary
                // through the middle of a 1024px bitmap at exactly the same page scale.
                val reference = Bitmap.createBitmap(1024,512,Bitmap.Config.ARGB_8888)
                reference.eraseColor(Color.WHITE)
                PDDocument.load(source).use { book ->
                    val page = Canvas(reference)
                    page.translate(512f-right.x,-right.y.toFloat())
                    page.scale(right.fullWidth/paper.x,right.fullHeight/paper.y)
                    com.tom_roush.pdfbox.rendering.PDFRenderer(book).renderPageToGraphics(0,
                        Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE },page)
                }
                val interior = Bitmap.createBitmap(1281,405,Bitmap.Config.ARGB_8888)
                val a = right.copy(x=right.x-512).destination(view)
                val b = right.destination(view)
                Canvas(interior).drawBitmap(reference,null,RectF(a.l,a.t,b.r,b.b),Paint(Paint.FILTER_BITMAP_FLAG))
                var delta = 0
                var light = 0
                var dark = 255
                for (y in 95..124) for (x in cx-16..cx+16) {
                    val sample = Color.red(seam.getPixel(x,y))
                    val expected = Color.red(interior.getPixel(x,y))
                    light = maxOf(light,sample)
                    dark = minOf(dark,sample)
                    delta = maxOf(delta,kotlin.math.abs(sample-expected))
                }
                results += listOf(quality,cx-16,cx+16,95,124,light-dark,delta).joinToString(",")
                assertTrue("missing fine lines at $quality",light-dark > 100)
                assertTrue("seam delta at $quality = $delta",delta <= 3)
            }
        }
        File(dir,"seams.csv").writeText(results.joinToString("\n"))
    }
}
