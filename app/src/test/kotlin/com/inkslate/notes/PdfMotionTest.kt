package com.inkslate.notes

import android.graphics.*
import com.inkslate.canvas.*
import com.inkslate.pdf.*
import com.tom_roush.pdfbox.pdmodel.*
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33],application=InkApplication::class,shadows=[SoftwarePdf::class,SoftwarePage::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PdfMotionTest {
    private val dir = File("../build/reports/v1.1-wave-a/samples/tiles").apply { mkdirs() }
    private val paper = Vec2(595f,842f)
    private val window = Vec2(800f,540f)
    private val fit = PageLayout(window,paper,24f,true,1).fitScale
    private val pane = DocumentPaneSession("motion",PageScene("page",paper.x,paper.y))

    private fun book(): File = dir.resolve("motion.pdf").also { file ->
        PDDocument().use { pdf ->
            repeat(2) {
                val page = PDPage(PDRectangle(paper.x,paper.y))
                pdf.addPage(page)
                PDPageContentStream(pdf,page).use { ink ->
                    ink.setNonStrokingColor(.25f,.5f,.9f)
                    ink.addRect(0f,0f,paper.x,paper.y)
                    ink.fill()
                }
            }
            pdf.save(file)
        }
    }

    private fun view(ratio: Float, dx: Float = 0f, dy: Float = 0f): PdfViewport {
        val scale = ratio*fit
        return PdfViewport(0,paper.x,paper.y,ViewportTransform(scale,
            (window-paper*scale)*.5f+Vec2(dx+.375f,dy-.625f)))
    }

    private class Probe(val image: Bitmap, val stress: Boolean) : Canvas(image) {
        val actual = mutableListOf<Bitmap>()
        override fun drawBitmap(bitmap: Bitmap, src: Rect?, dst: Rect, paint: Paint?) {
            actual += bitmap
            super.drawBitmap(bitmap,src,dst,if (stress) Paint(paint!!).apply { alpha=128 } else paint)
        }
        override fun drawBitmap(bitmap: Bitmap, src: Rect?, dst: RectF, paint: Paint?) {
            actual += bitmap
            super.drawBitmap(bitmap,src,dst,if (stress) Paint(paint!!).apply { alpha=128 } else paint)
        }
    }

    // Each test consumes a frame before the next draw. Reuse only the destination
    // and readback array. Source images remain owned by the real PDF caches.
    private val output by lazy { Bitmap.createBitmap(800,540,Bitmap.Config.ARGB_8888) }
    private val scan by lazy { IntArray(800*540) }

    private fun draw(pdf: PdfTiles, viewport: PdfViewport, keys: List<PdfTileKey>,
                     night: PdfNight? = null, stress: Boolean = false): Probe {
        val target = Probe(output,stress)
        val sheet = Sheet(pane,viewport.transform,paper.x,paper.y,PageTemplate.BLANK,null,false,pdf,keys)
        val renderer = InkRenderer(failed = { _, error -> throw error })
        renderer.drawScene(target,800,540,Frame(listOf(sheet),night!=null,1,night ?: PdfNight.SMART))
        return target
    }

    @Test fun exactHalfPixelCrossingsHaveSingleOwnershipInPartialAndCompleteFrames() = runBlocking {
        val rows = mutableListOf("zoom,stage,filter,alpha,draws,pixels,gapsOrOverlaps")
        val file = book()
        for (ratio in listOf(1.92f,4.08f,5.45f)) PdfTiles(file,PdfMemory(512,Long.MAX_VALUE)).use { pdf ->
            // At this scale, place the two first interior page edges exactly
            // through a device pixel centre, including their intersection.
            val scale = fit*ratio
            val page = PdfViewport(0,paper.x,paper.y,ViewportTransform(scale))
            val level = pdf.plan(listOf(page),800,540).first { !it.preview }
            fun shift(size: Float,pixels: Int) = (200.5-size.toDouble()*scale*512/pixels).toFloat()
            val offset = Vec2(shift(paper.x,level.fullWidth),shift(paper.y,level.fullHeight))
            val view = page.copy(transform=ViewportTransform(scale,offset))
            val keys = pdf.plan(listOf(view),800,540)
            val goal = keys.filterNot { it.preview }
            val crossing = goal.single { it.x==512 && it.y==512 }.destination(view)
            assertEquals(200.5f,crossing.l,0f)
            assertEquals(200.5f,crossing.t,0f)
            val reference = mutableMapOf<Pair<PdfNight?,Boolean>,Int>()
            for ((stage,load) in listOf("base" to keys.take(1),"partial" to goal.filter { it.x==it.y },
                    "complete" to goal)) {
                pdf.load(load) {}
                for (mode in listOf(null,PdfNight.SMART,PdfNight.DIM)) for (stress in listOf(false,true)) {
                    // The real filter is retained. A half-alpha diagnostic paint makes
                    // otherwise invisible double draws measurable over this solid PDF.
                    val probe = draw(pdf,view,keys,mode,stress)
                    val pixels = scan
                    probe.image.getPixels(pixels,0,800,0,0,800,540)
                    val expected = reference.getOrPut(mode to stress) { pixels[105*800+105] }
                    assertTrue(expected!=NIGHT_PAPER && expected!=Color.WHITE)
                    val mismatches = pixels.count { it!=expected }
                    rows += listOf(ratio,stage,mode ?: "light",if (stress) 128 else 255,probe.actual.size,
                        pixels.size,mismatches).joinToString(",")
                    if (!stress) dir.resolve("cross-$ratio-$stage-${mode ?: "light"}.png").outputStream().use {
                        assertTrue(probe.image.compress(Bitmap.CompressFormat.PNG,100,it))
                    }
                    assertEquals("$ratio $stage mode=$mode stress=$stress first=${pixels.indexOfFirst { it!=expected }}",
                        0,mismatches)
                }
            }
        }
        println("SEAMS half-pixel samples=${(rows.size-1)*800*540} holes=0 overlaps=0")
        dir.resolve("seams.csv").writeText(rows.joinToString("\n"))
    }

    @Test fun returningAcrossOnePixelDuringDetailRepairsOnlyTheSkippedTileBeforeReadAhead() = runTest {
        // Constrain the ring so the missing right-hand tile is outside even P3 in B.
        PdfTiles(book(),PdfMemory(34,Long.MAX_VALUE)).use { pdf ->
            val backend = pdf.software()
            val page = PdfViewport(0,paper.x,paper.y,ViewportTransform(6f))
            val level = pdf.plan(listOf(page),120,240).first { !it.preview }
            // Place a grid intersection just inside the bottom-right corner.
            val x = 119.5f-4*512*paper.x*page.transform.scale/level.fullWidth
            val y = 239.5f-4*512*paper.y*page.transform.scale/level.fullHeight
            fun plan(dx: Float) = pdf.request(listOf(page.copy(
                transform=ViewportTransform(6f,Vec2(x+dx,y)))),120,240) { offset ->
                if (offset==1) PlannedPage("next",1,paper.x,paper.y) else null
            }
            val a = plan(0f)
            val preview = a.visible.single { it.preview }
            val goal = a.visible.filterNot { it.preview }
            assertEquals(4,goal.size)
            val (one,two,three) = goal
            val started = List(2) { CompletableDeferred<Unit>() }
            val resume = List(2) { CountDownLatch(1) }
            val renders = CopyOnWriteArrayList<Bitmap>()
            backend.beforeRender = { _,image,_ ->
                renders += image
                // The preview runs first. Hold T1 for A -> B, then T3 after T2 was skipped.
                val i = renders.size-2
                if (i in started.indices) {
                    started[i].complete(Unit)
                    check(resume[i].await(10,TimeUnit.SECONDS))
                }
            }
            val done = CompletableDeferred<Unit>()
            val batches = mutableListOf<List<PdfTileKey>>()
            var paintedTwo = false
            var paintedBeforeP3 = false
            TileRequests<PdfTiles>(StandardTestDispatcher(testScheduler),{ source,keys,notify ->
                batches += keys
                val background = keys.last().page==1
                if (background) paintedBeforeP3 = paintedTwo
                source.load(keys,notify)
                if (background) done.complete(Unit)
            },{ if (it.peek(two)!=null) paintedTwo = true },{ _,e -> throw e },PdfTiles::isCurrent).use { requests ->
                fun submit(p: PdfWindowPlan) = requests.submit(pdf,p.visible,p.overscan+p.prefetch,p.generation)
                try {
                    submit(a)
                    started[0].await()
                    assertSame(renders.first(),pdf.peek(preview))
                    val b = plan(1f)
                    assertEquals(listOf(one,three),b.visible.filterNot { it.preview })
                    assertFalse(two in b.overscan)
                    submit(b)
                    resume[0].countDown()
                    started[1].await()
                    assertSame(renders[1],pdf.peek(one))
                    val back = plan(0f)
                    assertEquals(a.visible,back.visible)
                    assertNull(pdf.peek(two))
                    assertTrue(back.overscan.isNotEmpty())
                    assertEquals(1,back.prefetch.single().page)
                    submit(back)
                    resume[1].countDown()
                    done.await()

                    val order = goal.map { renders.indexOf(pdf.peek(it)) }
                    val ring = back.overscan.count { pdf.drawable(it)!=null }
                    val neighbour = pdf.drawable(back.prefetch.single())?.second
                    println("ABA detailIndices=$order paintedBeforeP3=$paintedBeforeP3 ring=$ring/${back.overscan.size} "+
                        "neighbour=${neighbour!=null} renders=${renders.size} batches=${batches.map { it.size }}")
                    assertEquals(listOf(1,4,2,3),order) // T1, T3, T4, then only T2
                    assertTrue(paintedBeforeP3)
                    assertEquals(listOf(listOf(preview),goal,goal,back.overscan+back.prefetch),batches)
                    assertEquals(back.overscan.size,ring)
                    assertSame(renders.last(),neighbour)
                    assertEquals(a.visible.size+ring+1,renders.size)
                } finally { resume.forEach { it.countDown() } }
            }
        }
    }

    @Test fun centreInFlightIsKeptAcrossThirtyPansAndOverscanCannotEvictTheLiveSet() = runBlocking {
        PdfTiles(book(),PdfMemory(96,Long.MAX_VALUE)).use { pdf ->
            val backend = pdf.software()
            fun plan(n: Int, page: Int = 0) = pdf.request(listOf(view(5.45f,-n*1.375f).copy(page=page)),800,540)
            val stale = plan(0,1)
            pdf.load(stale.visible+stale.overscan) {}
            val first = plan(0)
            pdf.load(first.visible.take(1)) {}
            val centre = first.visible.first { !it.preview }
            val started = CountDownLatch(1)
            val gate = CountDownLatch(1)
            var publishes = 0
            var draws = 0
            backend.beforeRender = { _,_,_ ->
                draws++
                started.countDown()
                check(gate.await(5,TimeUnit.SECONDS))
            }
            val load = async(Dispatchers.IO) { pdf.load(listOf(centre)) { publishes++ } }
            try {
                assertTrue(started.await(5,TimeUnit.SECONDS))
                for (i in 1..30) assertTrue(centre in plan(i).visible)
            } finally { gate.countDown() }
            withTimeout(5000) { load.await() }
            assertEquals(1,publishes)
            assertEquals(1,draws)
            val now = plan(30)
            pdf.load(now.visible) {}
            val pinned = now.visible.associateWith { checkNotNull(pdf.peek(it)) }
            val expected = now.visible.count { !it.preview }
            assertEquals(expected,draws)
            assertTrue(now.overscan.isNotEmpty())
            pdf.load(now.overscan) {}
            assertEquals(expected+now.overscan.size,draws)
            assertTrue(now.overscan.all { pdf.drawable(it)!=null })
            assertTrue(stale.visible.any { !it.preview && pdf.drawable(it)==null })
            for ((key,image) in pinned) {
                assertSame(image,pdf.peek(key))
                assertFalse(image.isRecycled)
            }
            assertTrue(pdf.cached("detail")<=pdf.memory.detail)
            println("INFLIGHT centre=$centre moves=30 firstPublished=$publishes visible=$expected "+
                "ring=${now.overscan.size} renders=$draws detail=${pdf.cached("detail")} cap=${pdf.memory.detail}")
        }
    }

    @Test fun freshPreviewJumpsAheadOfAnOverscanRingAndQueuedThumbnailAtTheNativeBoundary() = runBlocking {
        PdfTiles(book(),PdfMemory(192,Long.MAX_VALUE)).use { pdf ->
            val backend = pdf.software()
            val first = pdf.request(listOf(view(5.45f)),800,540)
            pdf.load(first.visible) {}
            val gate = CountDownLatch(1)
            val start = CountDownLatch(1)
            val order = CopyOnWriteArrayList<String>()
            backend.beforeRender = { page,image,_ ->
                order += if (image.width==90) "thumb" else "p$page"
                if (order.size==1) { start.countDown(); check(gate.await(5,TimeUnit.SECONDS)) }
            }
            val ring = async(Dispatchers.IO) { pdf.load(first.overscan) { order += "stale" } }
            try {
                assertTrue(start.await(5,TimeUnit.SECONDS))
                val thumb = async(start=CoroutineStart.UNDISPATCHED) { pdf.thumbnail(0,90,120) }
                val next = pdf.request(listOf(view(5.45f).copy(page=1)),800,540)
                val high = async(start=CoroutineStart.UNDISPATCHED) {
                    pdf.load(next.visible.take(1)) { order += "published" }
                }
                gate.countDown()
                withTimeout(5000) { high.await(); ring.await(); thumb.await() }
                println("RING_PREEMPT $order")
                assertEquals(listOf("p0","p1","published","thumb"),order.toList())
                assertNull(pdf.drawable(first.overscan.first()))
            } finally { gate.countDown() }
        }
    }

    @Test fun highZoomPanReusesResidentPixelsInsteadOfRenderingEveryBlockAgain() = runBlocking {
        PdfTiles(book(),PdfMemory(256,256L shl 20)).use { pdf ->
            val backend = pdf.software()
            var calls = 0
            backend.beforeRender = { _,_,_ -> calls++ }
            var previous = emptyList<PdfTileKey>()
            var hits = 0
            var needed = 0
            var detailDraws = 0
            val rows = mutableListOf("step,keys,ramHits,retainedKeys,detailDrawsBeforeLoad,renderCalls")
            for (i in 0..30) {
                val viewport = view(5.45f,-i*5f,-i*3f)
                val keys = pdf.plan(listOf(viewport),800,540)
                val detail = keys.filterNot { it.preview }
                val resident = detail.mapNotNull { pdf.peek(it) }
                var sharp = 0
                if (i>0) {
                    val images = draw(pdf,viewport,keys).actual
                    sharp = images.count { it in resident }
                    if (sharp>0) detailDraws++
                    needed += detail.size
                    hits += resident.size
                }
                calls = 0
                pdf.load(keys) {}
                rows += listOf(i,detail.size,resident.size,detail.count { it in previous },sharp,calls).joinToString(",")
                assertTrue(keys.all { pdf.peek(it)!=null })
                assertEquals(detail.size-resident.size+(if (i==0) 1 else 0),calls)
                previous = detail
            }
            dir.resolve("pan.csv").writeText(rows.joinToString("\n"))
            println("PAN545 ramHits=$hits needed=$needed sharpBeforeLoad=$detailDraws/30")
            assertTrue(needed>0 && hits*100 >= needed*85)
            assertEquals(30,detailDraws)
        }
    }

    @Test fun pinchRetainsTheOldLevelUntilAllTargetTilesAreComplete() = runBlocking {
        PdfTiles(book(),PdfMemory(512,Long.MAX_VALUE)).use { pdf ->
            val initial = view(1.92f)
            val first = pdf.plan(listOf(initial),800,540)
            pdf.load(first) {}
            val base = requireNotNull(pdf.peek(first.single { it.preview }))
            val old = first.filterNot { it.preview }.map { requireNotNull(pdf.peek(it)) }
            assertTrue(old.isNotEmpty())
            val counts = mutableListOf<Int>()
            for (ratio in listOf(4.08f,5.45f)) {
                val next = view(ratio)
                val keys = pdf.plan(listOf(next),800,540)
                val actual = draw(pdf,next,keys).actual
                counts += actual.count { it in old }
                println("PINCH ratio=$ratio old=${counts.last()} preview=${actual.count { it===base }}")
            }
            assertTrue(counts.all { it>0 })
            val final = view(5.45f)
            val keys = pdf.plan(listOf(final),800,540)
            val goal = keys.filterNot { it.preview }
            pdf.load(goal.take(1)) {}
            val partial = draw(pdf,final,keys).actual
            assertTrue(partial.any { it in old })
            assertTrue(partial.contains(pdf.peek(goal.first())))
            pdf.load(keys) {}
            val complete = draw(pdf,final,keys).actual
            assertEquals(goal.size,complete.size)
            assertEquals(goal.map { pdf.peek(it) }.toSet(),complete.toSet())
            assertTrue(complete.none { it in old || it===base })
        }
    }

    @Test fun anInterruptedIntermediateLevelMustNotReplaceSharpCornersWithThePreview() = runBlocking {
        PdfTiles(book(),PdfMemory(512,Long.MAX_VALUE)).use { pdf ->
            fun keys(ratio: Float) = pdf.plan(listOf(view(ratio)),800,540)
            val initial = keys(1.92f)
            pdf.load(initial) {}
            val base = checkNotNull(pdf.peek(initial.first()))
            val low = initial.drop(1).map { checkNotNull(pdf.peek(it)) }
            val middle = keys(4.08f).first { !it.preview }
            pdf.load(listOf(middle)) {}
            val center = checkNotNull(pdf.peek(middle))
            val goal = keys(5.45f)
            val before = draw(pdf,view(5.45f),goal,PdfNight.SMART,stress=true)
            println("PINCH_PARTIAL low=${before.actual.count { it in low }} middle=${before.actual.count { it===center }}")
            assertTrue(center in before.actual)
            assertTrue(before.actual.any { it in low })
            val pixels = scan
            before.image.getPixels(pixels,0,800,0,0,800,540)
            assertTrue(pixels.all { it==pixels.first() })
            // A nearest higher level wins on the way down. A retired generation
            // cannot be borrowed for either a new level or a delayed old frame.
            pdf.load(goal) {}
            val high = goal.drop(1).map { checkNotNull(pdf.peek(it)) }
            val down = keys(3.1f)
            val visible = draw(pdf,view(3.1f),down).actual
            assertTrue(center in visible)
            assertTrue(visible.any { it in high })
            pdf.setQuality(PdfQuality.STANDARD)
            val old = draw(pdf,view(3.1f),down).actual
            assertEquals(listOf(base),old)
            val fresh = draw(pdf,view(3.1f),keys(3.1f)).actual
            assertEquals(listOf(base),fresh)
            assertTrue((low+high+center).none { it.isRecycled })
        }
    }

    @Test fun warmedRingCoversEveryNewStripBeforeStreamingStarts() = runBlocking {
        PdfTiles(book(),PdfMemory(256,256L shl 20)).use { pdf ->
            val backend = pdf.software()
            var calls = 0
            backend.beforeRender = { _,_,_ -> calls++ }
            var visible = 0
            var ringDraws = 0
            var previous = emptyList<PdfTileKey>()
            var edges = 0
            for (step in 0..30) {
                val view = view(5.45f,-step*5f,-step*3f)
                val plan = pdf.request(listOf(view),800,540)
                val goal = plan.visible.filterNot { it.preview }
                if (step>0) {
                    val pixels = goal.map { checkNotNull(pdf.peek(it)) }
                    val drawn = draw(pdf,view,plan.visible).actual
                    // Planning includes a subpixel sliver even if the rounded
                    // half-open destination owns no screen pixel on this frame.
                    val owned = pixels.filterIndexed { i,_ ->
                        val d = goal[i].destination(view)
                        Math.round(d.l)<800 && Math.round(d.t)<540 && Math.round(d.r)>0 && Math.round(d.b)>0
                    }
                    assertTrue(owned.isNotEmpty())
                    assertEquals(owned,drawn)
                    visible += pixels.size
                    edges += goal.count { it !in previous }
                }
                calls = 0
                pdf.load(plan.visible) {}
                if (step>0) assertEquals(0,calls)
                previous = goal
                calls = 0
                pdf.load(plan.overscan) {}
                if (step>0) ringDraws += calls
                assertTrue(plan.overscan.isNotEmpty())
                assertTrue(plan.visible.all { pdf.peek(it)!=null })
            }
            assertTrue(edges>0 && ringDraws>0)
            println("WARM545 sharp=$visible required=$visible newStrips=$edges P2=0 ringRefills=$ringDraws")
        }
    }

    @Test fun outerPageEdgesUseTheSamePixelBoundsAsThePreviewAndLastTile() = runBlocking {
        val file = book()
        var samples = 0
        for (ratio in listOf(1.92f,4.08f,5.45f)) PdfTiles(file,PdfMemory(512,Long.MAX_VALUE)).use { pdf ->
            val scale = ratio*fit
            for (end in listOf(true,false)) {
                val offset = if (end) Vec2((620.5-paper.x.toDouble()*scale).toFloat(),
                    (428.5-paper.y.toDouble()*scale).toFloat()) else Vec2(110.5f,93.5f)
                val view = PdfViewport(0,paper.x,paper.y,ViewportTransform(scale,offset))
                val plan = pdf.plan(listOf(view),800,540)
                val bounds = plan.first { it.preview }.destination(view)
                val clip = Rect(Math.round(bounds.l),Math.round(bounds.t),Math.round(bounds.r),Math.round(bounds.b))
                val tiles = plan.filterNot { it.preview }
                assertTrue(tiles.size>1)
                for (stage in listOf(plan.take(1),tiles.take(1),tiles)) {
                    pdf.load(stage) {}
                    for (mode in listOf(null,PdfNight.SMART,PdfNight.DIM)) {
                        val image = draw(pdf,view,plan,mode).image
                        val pixels = scan
                        image.getPixels(pixels,0,800,0,0,800,540)
                        val paperPixel = pixels[300*800+330]
                        val surround = if (mode==null) 0xffe4eaed.toInt() else 0xff10151b.toInt()
                        assertNotEquals(paperPixel,surround)
                        val x = if (end) clip.right else clip.left
                        val y = if (end) clip.bottom else clip.top
                        fun checkAt(i: Int,j: Int) {
                            val expected = if (clip.contains(i,j)) paperPixel else surround
                            val actual = pixels[j*800+i]
                            if (expected!=actual) assertEquals(
                                "zoom=$ratio end=$end stage=${stage.size} mode=$mode clip=$clip ($i,$j)",expected,actual)
                            samples++
                        }
                        for (d in -2..2) {
                            for (i in 0 until 800) checkAt(i,y+d)
                            for (j in 0 until 540) checkAt(x+d,j)
                        }
                    }
                }
            }
        }
        println("OUTER samples=$samples errors=0")
    }

    @Test fun aFullDetailCacheRetainsSharpPixelsUntilTheNewLevelOwnsTheirRegion() = runBlocking {
        val w = 1600
        val h = 1100
        val window = Vec2(w.toFloat(),h.toFloat())
        val scale = PageLayout(window,paper,24f,false,1).fitScale
        val out = Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888)
        val renderer = InkRenderer(failed = { _,error -> throw error })
        fun centered(zoom: Float) = PdfViewport(0,paper.x,paper.y,
            ViewportTransform(zoom*scale,(window-paper*(zoom*scale))*.5f))
        val file = book()
        for (zoom in listOf(4.08f,5.45f)) PdfTiles(file,PdfMemory(192,Long.MAX_VALUE)).use { pdf ->
            pdf.setQuality(PdfQuality.ULTRA)
            val old = pdf.request(listOf(centered(1.92f)),w,h)
            pdf.load(old.visible+old.overscan) {}
            val base = checkNotNull(pdf.peek(old.visible.first()))
            val start = pdf.cached("detail")
            val page = centered(zoom)
            val current = pdf.request(listOf(page),w,h)
            val tiles = current.visible.filterNot { it.preview }
            assertNotEquals(old.visible.last().fullWidth,tiles.last().fullWidth)
            assertTrue(start + tiles.sumOf { it.bytes } > pdf.memory.detail)
            val frame = Frame(listOf(Sheet(pane,page.transform,paper.x,paper.y,PageTemplate.BLANK,null,
                false,pdf,current.visible)),false,1,PdfNight.SMART)
            val night = frame.copy(dark=true)
            val leaked = mutableListOf<Int>()
            for (n in 0..tiles.size) {
                if (n>0) pdf.load(listOf(tiles[n-1])) {}
                val probe = Probe(out,false)
                renderer.drawScene(probe,w,h,frame)
                if (base in probe.actual) leaked += n
                assertTrue(probe.actual.isNotEmpty())
                // Match the full-size filtered draws at the first eviction and
                // just before the last handoff, in addition to every light frame.
                if (n==6 || n==tiles.size-1) {
                    val smart = Probe(out,false)
                    renderer.drawScene(smart,w,h,night)
                    assertEquals(probe.actual,smart.actual)
                    assertFalse(base in smart.actual)
                }
                assertTrue(pdf.cached("detail")<=pdf.memory.detail)
                for (i in 0 until n) assertNotNull(pdf.peek(tiles[i]))
            }
            println("HANDOFF_FULL ratio=$zoom old=$start incoming=${tiles.sumOf { it.bytes }} "+
                "limit=${pdf.memory.detail} stages=${tiles.size+1} previewAt=$leaked")
            assertTrue("zoom=$zoom previewAt=$leaked",leaked.isEmpty())
        }
    }
}
