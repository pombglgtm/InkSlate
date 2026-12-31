package com.inkslate.notes

import com.inkslate.canvas.Vec2
import com.inkslate.canvas.ViewportTransform
import com.inkslate.pdf.*
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33],application=InkApplication::class,shadows=[SoftwarePdf::class,SoftwarePage::class])
class PdfReadingCacheTest {
    private fun book(): File {
        val file = File(RuntimeEnvironment.getApplication().cacheDir,"reading.pdf")
        PDDocument().use { doc ->
            repeat(24) { doc.addPage(PDPage(PDRectangle(595f,842f))) }
            doc.save(file)
        }
        return file
    }

    private fun view(index: Int,y: Float=0f) =
        PdfViewport(index,595f,842f,ViewportTransform(2f,Vec2(0f,y)))

    @Test fun returningToElevenAfterTwelveAndAnEdgeOfThirteenDoesNotRenderAgain() = runBlocking {
        val file = book()
        val redraws = mutableListOf<Int>()
        for (heap in listOf(192,256)) {
            PdfTiles(file,PdfMemory(heap,heap.toLong() shl 20)).use { pdf ->
                val backend = pdf.software()
                val calls = mutableListOf<Int>()
                backend.beforeRender = { page,_,_ -> calls += page }
                fun keys(vararg pages: PdfViewport) =
                    pdf.plan(pages.toList(),1200,1720).filter { it.preview }
                val first = keys(view(10))
                pdf.load(first) {}
                val original = checkNotNull(pdf.peek(first.single()))
                val next = keys(view(11),view(12,1696f))
                pdf.load(next) {}
                val back = keys(view(10))
                val hit = pdf.peek(back.single()) === original
                val before = calls.size
                pdf.load(back) {}
                val count = calls.size-before
                println("PAGE_RETURN heap=$heap first=${original.width}x${original.height} renders=$calls hit=$hit redraws=$count")
                assertEquals(2,next.size)
                assertNotNull(pdf.peek(back.single()))
                redraws += count
                if (count == 0) assertSame(original,pdf.peek(back.single()))
            }
        }
        assertEquals(listOf(0,0),redraws)
    }

    @Test fun fullPagesSurviveContiguousReadingOnBothSingleAndSplitHeaps() = runBlocking {
        val file = book()
        val residual = mutableListOf<Int>()
        for (heap in listOf(192,256,384,512)) for (panes in 1..2) {
            val memory = PdfMemory(heap/panes,(heap.toLong() shl 20)/panes)
            val target = when (heap/panes) {
                512 -> 10
                384 -> 8
                256,192 -> 7
                else -> 5
            }
            PdfTiles(file,memory).use { pdf ->
                val handle = pdf.software()
                var calls = 0
                handle.beforeRender = { _,_,_ -> calls++ }
                fun preview(page: Int) = pdf.plan(listOf(view(page)),1200,1720).single { it.preview }
                val keys = List(target) { preview(10+it) }
                for (key in keys) {
                    pdf.load(listOf(preview(key.page))) {}
                    assertTrue(pdf.cached("previews")<=memory.previews)
                }
                val hits = keys.count { pdf.peek(preview(it.page)) != null }
                val key = keys.first()
                println("RESIDENT heap=$heap panes=$panes limit=${memory.limit} inFlight=${memory.inFlight} " +
                    "thumbs=${memory.thumbnails} detail=${memory.detail} previews=${memory.previews} " +
                    "size=${key.width}x${key.height} bytes=${key.bytes} capacity=${memory.previews/key.bytes} hits=$hits/$target")
                assertEquals(target,calls)
                residual += target-hits
            }
        }
        assertEquals(List(8) { 0 },residual)
    }

    @Test fun cachedPageIsDrawableDuringTheGapBetweenWindowPlans() = runBlocking {
        PdfTiles(book(),PdfMemory(256,256L shl 20)).use { pdf ->
            val first = pdf.plan(listOf(view(10)),1200,1720).first()
            pdf.load(listOf(first)) {}
            val image = checkNotNull(pdf.peek(first))
            val next = pdf.plan(listOf(view(11)),1200,1720).first()
            assertNull(pdf.peek(first))
            assertNull(pdf.drawable(next))
            assertSame(image,pdf.drawable(first)?.second)
        }
    }

    @Test fun onlyWholePagesCanBorrowAThumbnailAndTheExactPreviewWinsUntilMemoryPressure() = runBlocking {
        val pdf = PdfTiles(book(),PdfMemory(192,192L shl 20))
        pdf.use {
            val thumb = pdf.thumbnail(10,120,170)
            val plan = pdf.plan(listOf(view(10)),1200,1720)
            val key = plan.first()
            val patch = plan.first { !it.preview }
            assertNull(pdf.peek(key))
            assertSame(thumb,pdf.drawable(key)?.second)
            assertNull(pdf.drawable(patch))
            pdf.load(listOf(key,patch)) {}
            val original = requireNotNull(pdf.peek(key))
            assertSame(original,pdf.drawable(key)?.second)
            val detail = checkNotNull(pdf.peek(patch))
            pdf.plan(listOf(view(11)),1200,1720)
            assertNull(pdf.peek(key))
            assertNull(pdf.peek(patch))
            assertSame(detail,pdf.drawable(patch)?.second)
            assertNull(pdf.drawable(key.copy(page=11)))
            assertSame(original,pdf.drawable(key.copy(fullHeight=key.height-1))?.second)
            assertTrue(pdf.reduceMemory())
            assertNull(pdf.drawable(key))
            assertNull(pdf.drawable(patch))
            assertFalse(original.isRecycled)
            val low = pdf.thumbnail(10,64,90)
            assertSame(low,pdf.drawable(key)?.second)
            pdf.close()
            assertNull(pdf.drawable(key))
            assertFalse(low.isRecycled)
        }
    }

    private fun reference(page: Int?) = PlannedPage("p$page",page,595f,842f)

    @Test fun prefetchUsesLogicalNeighboursWithoutOpeningBlanksOrReorderingTheSource() = runBlocking {
        val file = book()
        val reordered = listOf(21,5,10,null,4).map { reference(it) }
        for (heap in listOf(96,192,256)) {
            PdfTiles(file,PdfMemory(heap,Long.MAX_VALUE)).use { pdf ->
                val handle = pdf.software()
                val order = mutableListOf<Int>()
                handle.beforeRender = { page,_,_ -> order += page }
                val plan = pdf.request(listOf(view(10)),320,280) { reordered.getOrNull(2+it) }
                val expected = if (heap==96) listOf(5) else listOf(5,4,21)
                assertEquals(expected,plan.prefetch.map { it.page })
                var notices = 0
                pdf.load(plan.visible) {}
                pdf.load(plan.prefetch) { notices++ }
                assertEquals(expected.size,notices)
                assertEquals(expected,order.filterNot { it==10 })
                assertTrue(plan.prefetch.all { pdf.peek(it)==null && pdf.drawable(it)!=null })
                val previous = order.size
                for (key in plan.prefetch) {
                    val visible = pdf.plan(listOf(view(key.page)),320,280).first()
                    assertEquals(key,visible)
                    assertNotNull(pdf.peek(visible))
                    pdf.load(listOf(visible)) {}
                }
                assertEquals(previous,order.size)
                val first = pdf.request(listOf(view(21)),320,280) { reordered.getOrNull(it) }
                assertEquals(if (heap==96) listOf(5) else listOf(5,10),first.prefetch.map { it.page })
                val blank = pdf.request(emptyList(),320,280) { reordered.getOrNull(3+it) }
                assertTrue(blank.visible.isEmpty())
                assertEquals(if (heap==96) listOf(4,10) else listOf(4,10,5),blank.prefetch.map { it.page })
                assertTrue(pdf.reduceMemory())
                assertTrue(pdf.request(listOf(view(10)),320,280) { reordered.getOrNull(2+it) }.prefetch.isEmpty())
            }
        }
    }

    @Test fun aPromotedNativePreviewSurvivesCancellationAndSignalsBeforeTheNextOpen() = runBlocking {
        PdfTiles(book(),PdfMemory(256,Long.MAX_VALUE)).use { pdf ->
            val handle = pdf.software()
            val plan = pdf.request(listOf(view(10)),320,280) { reference(10+it) }
            assertEquals(listOf(11,9,12,8),plan.prefetch.map { it.page })
            pdf.load(plan.visible) {}
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val events = mutableListOf<String>()
            handle.beforeRender = { number,_,_ ->
                events += "start$number"
                if (number==11) {
                    started.countDown()
                    check(release.await(5,TimeUnit.SECONDS))
                }
            }
            val low = launch(start=CoroutineStart.UNDISPATCHED) {
                pdf.load(plan.prefetch) { events += "published" }
            }
            try {
                assertTrue(started.await(5,TimeUnit.SECONDS))
                val visible = pdf.plan(listOf(view(11),view(12,1696f)),1200,1720).filter { it.preview }
                assertEquals(visible.first(),plan.prefetch.first())
                low.cancel()
                val high = async(start=CoroutineStart.UNDISPATCHED) { pdf.load(visible) {} }
                release.countDown()
                withTimeout(5000) { low.join(); high.await() }
                assertTrue(low.isCancelled)
                assertEquals(listOf("start11","published","start12"),events)
                assertTrue(visible.all { pdf.peek(it)!=null })
            } finally { release.countDown() }
        }
    }

    @Test fun retiredNativePreviewsCannotCrossPressureQualityDetachOrClose() = runBlocking {
        val file = book()
        for (action in listOf("pressure","quality","detach","close")) {
            PdfTiles(file,PdfMemory(256,Long.MAX_VALUE)).use { pdf ->
                val handle = pdf.software()
                val owner = PdfWindow()
                val begin = CountDownLatch(1)
                val gate = CountDownLatch(1)
                val notices = AtomicInteger()
                val plan = pdf.request(listOf(view(10)),320,280,owner) { reference(10+it) }
                pdf.load(plan.visible) {}
                handle.beforeRender = { _,_,_ -> begin.countDown(); check(gate.await(5,TimeUnit.SECONDS)) }
                val draw = async(start=CoroutineStart.UNDISPATCHED) { pdf.load(plan.prefetch) { notices.incrementAndGet() } }
                try {
                    assertTrue(begin.await(5,TimeUnit.SECONDS))
                    when (action) {
                        "pressure" -> { assertTrue(pdf.reduceMemory()); pdf.plan(listOf(view(11)),320,280,owner) }
                        "quality" -> { pdf.setQuality(PdfQuality.ULTRA); pdf.plan(listOf(view(11)),320,280,owner) }
                        "detach" -> pdf.release(owner)
                        else -> pdf.close()
                    }
                } finally { gate.countDown() }
                withTimeout(5000) { draw.await() }
                assertEquals(action,0,notices.get())
                assertNull(action,pdf.drawable(plan.prefetch.first()))
                if (action=="close") withTimeout(5000) { while (!handle.closed) delay(5) }
            }
        }
    }

    @Test fun aVisiblePageOvertakesQueuedThumbsAndIndexAfterOneAlreadyActiveReadAhead() = runBlocking {
        val file = book()
        PdfTiles(file,PdfMemory(256,Long.MAX_VALUE)).use { pdf ->
            val backend = pdf.software()
            val plan = pdf.request(listOf(view(10)),300,300) { reference(10+it) }
            pdf.load(plan.visible) {}
            val gate = CountDownLatch(1)
            val busy = CountDownLatch(1)
            val renders = java.util.concurrent.CopyOnWriteArrayList<String>()
            backend.beforeRender = { page,_,_ ->
                renders += "p$page"
                if (page==11) { busy.countDown(); check(gate.await(5,TimeUnit.SECONDS)) }
            }
            val old = async(start=CoroutineStart.UNDISPATCHED) {
                pdf.load(plan.prefetch) { fail("obsolete neighbour published") }
            }
            try {
                assertTrue(busy.await(5,TimeUnit.SECONDS))
                val thumbs = (1..4).map { i ->
                    async(start=CoroutineStart.UNDISPATCHED) { pdf.thumbnail(i,90,120) }
                }
                val index = async(start=CoroutineStart.UNDISPATCHED) {
                    SourcePdf.extract(file,listOf(7,8),pdf::awaitBackground) { i,_ -> renders += "index$i" }
                }
                assertFalse(index.isCompleted)
                val change = pdf.plan(listOf(view(20)),300,300)
                val detail = async(start=CoroutineStart.UNDISPATCHED) {
                    pdf.load(change.filterNot { it.preview }) { renders += "detail" }
                }
                val now = async(start=CoroutineStart.UNDISPATCHED) {
                    pdf.load(change.filter { it.preview }) { renders += "visible" }
                }
                assertEquals(listOf("p11"),renders.toList())
                gate.countDown()
                withTimeout(5000) { now.await(); detail.await(); old.await(); thumbs.awaitAll(); index.await() }
                println("NATIVE_ORDER $renders")
                val foreground = listOf("p11","p20","visible") +
                    change.filterNot { it.preview }.flatMap { listOf("p20","detail") }
                assertEquals(foreground,renders.take(foreground.size))
                assertEquals(setOf("p1","p2","p3","p4","index7","index8"),renders.drop(foreground.size).toSet())
                assertEquals(foreground.size+6,renders.size)
                assertNull(pdf.drawable(plan.prefetch.first()))
            } finally { gate.countDown() }
        }
    }

    @Test fun aLongDetailPageYieldsBetweenBlocksToTheOtherViewsVisiblePreview() = runBlocking {
        PdfTiles(book(),PdfMemory(256,Long.MAX_VALUE)).use { pdf ->
            val main = PdfWindow()
            val dock = PdfWindow(dock=true)
            val backend = pdf.software()
            val first = pdf.request(listOf(view(10)),900,840,main,true) { reference(10+it) }
            pdf.load(first.visible.filter { it.preview }) {}
            val patches = first.visible.filterNot { it.preview }
            assertTrue(patches.size>1)
            val gate = CountDownLatch(1)
            val busy = CountDownLatch(1)
            val order = mutableListOf<Int>()
            backend.beforeRender = { page,_,_ ->
                order += page
                if (order.size==1) { busy.countDown(); check(gate.await(5,TimeUnit.SECONDS)) }
            }
            val before = backend.openings
            val detail = async(start=CoroutineStart.UNDISPATCHED) { pdf.load(patches) {} }
            try {
                assertTrue(busy.await(5,TimeUnit.SECONDS))
                val second = pdf.request(listOf(view(11)),300,280,dock,true)
                val high = async(start=CoroutineStart.UNDISPATCHED) {
                    pdf.load(second.visible.filter { it.preview }) {}
                }
                gate.countDown()
                withTimeout(5000) { high.await(); detail.await() }
                assertEquals(listOf(10,11)+List(patches.size-1) { 10 },order)
                assertEquals(before+3,backend.openings)
                assertTrue(first.visible.all { pdf.peek(it)!=null })
                // No read-ahead until both views have completed their crops.
                assertEquals(listOf(9,12,8),second.prefetch.map { it.page })
                pdf.load(second.prefetch) { fail("the dock is still missing detail") }
                assertEquals(before+3,backend.openings)
                pdf.load(second.visible) {}
                pdf.load(second.prefetch) {}
                assertEquals(listOf(9,12,8),order.takeLast(3))
                assertTrue(second.visible.all { pdf.peek(it)!=null })
                pdf.release(main)
                assertTrue(second.visible.all { pdf.peek(it)!=null })
                pdf.release(dock)
                assertTrue(second.visible.none { pdf.peek(it)!=null })
            } finally { gate.countDown() }
        }
    }
}
