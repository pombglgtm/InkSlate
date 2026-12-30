package com.inkslate.notes

import com.inkslate.pdf.PdfTileKey
import com.inkslate.pdf.PdfMemory
import com.inkslate.pdf.PdfPatch
import com.inkslate.pdf.PdfQuality
import com.inkslate.pdf.PdfViewport
import com.inkslate.canvas.Vec2
import com.inkslate.canvas.ViewportTransform
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TileRequestsTest {
    // Debounce, cancellation during the delay and failure retry refer to precise crops.
    // A whole-page preview is now intentionally submitted on the first input sample.
    private val heap = PdfMemory(256,256L shl 20)
    private fun keys(page: Int) = heap.plan(listOf(
        PdfViewport(page,595f,842f,ViewportTransform(2f))),400,300,PdfQuality.HIGH)
        .filterIsInstance<PdfPatch>()

    @Test fun thirtyFloatingOffsetsKeepOnePreviewAndPaintBeforeScrollingStops() = runTest {
        val memory = PdfMemory(256,256L shl 20)
        val starts = mutableListOf<Long>()
        var cancelled = 0
        val paints = mutableListOf<Long>()
        val detail = mutableListOf<Pair<Long,Float>>()
        val requests = TileRequests<String>(StandardTestDispatcher(testScheduler),{ _,keys,ready ->
            if (keys.all { it.preview }) {
                starts += currentTime
                try { delay(120) }
                catch (e: CancellationException) { cancelled++; throw e }
            } else {
                val first = keys.first() as PdfPatch
                detail += currentTime to first.view.transform.offset.y
            }
            ready()
        },{ paints += currentTime },{ _,e -> throw e })
        requests.use {
            repeat(30) { i ->
                val tr = ViewportTransform(3f,Vec2(-24f,-i*.375f))
                requests.submit("pdf",memory.plan(listOf(PdfViewport(11,595f,842f,tr)),900,1440,PdfQuality.HIGH))
                advanceTimeBy(8)
            }
            val onMove = paints.toList()
            assertTrue(detail.isEmpty())
            advanceUntilIdle()
            println("SCROLL moves=30 starts=${starts.size} cancelled=$cancelled onMove=$onMove paints=$paints detail=$detail")
            assertEquals(listOf(0L),starts)
            assertEquals(0,cancelled)
            assertEquals(listOf(120L),onMove)
            assertEquals(-29*.375f,detail.single().second,0f)
            assertTrue(detail.single().first-29*8 in 60L..90L)
        }
    }

    @Test fun fastPansPaintPreviewsAndOnlyTheFinalPreciseCropIsRendered() = runTest {
        val memory = PdfMemory(512, 512L shl 20)
        val precise = mutableListOf<Float>()
        var previews = 0
        val requests = TileRequests<String>(StandardTestDispatcher(testScheduler), { _, tiles, ready ->
            if (tiles.all { it.preview }) previews++
            else {
                assertTrue(tiles.all { it is PdfPatch })
                precise.add((tiles.first() as PdfPatch).view.transform.offset.x)
            }
            ready()
        }, {}, { _, e -> throw e })
        requests.use {
            repeat(240) { i ->
                val view = PdfViewport(2,595f,842f,ViewportTransform(8f,Vec2(-i*.375f,-82.25f)))
                requests.submit("doc",memory.plan(listOf(view),2800,1800,PdfQuality.HIGH))
                advanceTimeBy(8)
            }
            assertTrue(previews > 0)
            assertTrue(precise.isEmpty())
            advanceUntilIdle()
            assertEquals(listOf(-239*.375f),precise)
        }
    }

    @Test fun sameCropCanRetryAfterFailureWithoutTimerOrDetachedWork() = runTest {
        var calls = 0
        var failures = 0
        var paints = 0
        val requests = TileRequests<String>(StandardTestDispatcher(testScheduler), { _, _, ready ->
            if (++calls == 1) error("synthetic raster fault")
            ready()
        }, { paints++ }, { _, _ -> failures++ })
        requests.submit("doc",keys(3))
        advanceTimeBy(60_000)
        assertEquals(1,calls)
        assertEquals(1,failures)
        requests.submit("doc",keys(3))
        advanceUntilIdle()
        assertEquals(1,paints)
        requests.close()
        requests.submit("doc",keys(8))
        advanceUntilIdle()
        assertEquals(2,calls)
    }

    @Test fun pinchBurstDebouncesWorkAndCoalescesTileNotifications() = runTest {
        val loaded = mutableListOf<Int>()
        val displayed = mutableListOf<String>()
        val requests = TileRequests<String>(StandardTestDispatcher(testScheduler), { _, keys, ready ->
            loaded.add(keys.single().page)
            repeat(500) { ready() }
        }, { displayed.add(it) }, { _, e -> throw e })
        requests.use {
            repeat(2000) { i -> requests.submit("doc", keys(i)) }
            runCurrent()
            advanceTimeBy(12)
            assertTrue(loaded.isEmpty())
            advanceUntilIdle()
            assertEquals(listOf(1999), loaded)
            assertEquals(listOf("doc"), displayed)
            requests.submit("doc", keys(1999))
            advanceUntilIdle()
            assertEquals(1, loaded.size)
        }
    }

    @Test fun changingSourceCancelsImmediatelyAndOldCallbacksNeverRedrawAnotherDocument() = runTest {
        val events = mutableListOf<String>()
        val callbacks = mutableListOf<() -> Unit>()
        val requests = TileRequests<String>(StandardTestDispatcher(testScheduler), { doc, _, ready ->
            events.add("begin $doc")
            callbacks.add(ready)
            try { awaitCancellation() } finally { events.add("stop $doc") }
        }, { events.add("paint $it") }, { _, e -> throw e })
        requests.submit("old", keys(1))
        advanceUntilIdle()
        requests.submit("new", keys(1))
        runCurrent()
        assertEquals(listOf("begin old", "stop old"), events)
        callbacks.first()()
        advanceUntilIdle()
        callbacks.last()()
        callbacks.first()()
        runCurrent()
        requests.close()
        callbacks.last()()
        advanceUntilIdle()
        assertEquals(listOf("begin old", "stop old", "begin new", "paint new", "stop new"), events)
    }

    @Test fun lostSurfaceInvalidatesTheBatchAndRenderFailureDoesNotKillTheCollector() = runTest {
        val result = mutableListOf<String>()
        val requests = TileRequests<String>(StandardTestDispatcher(testScheduler), { _, keys, ready ->
            when (keys.single().page) {
                0 -> error("bad region")
                1 -> throw OutOfMemoryError("injected")
                else -> ready()
            }
        }, { result.add(it) }, { _, e -> result.add(e.javaClass.simpleName) })
        requests.use {
            requests.submit("old", keys(5))
            runCurrent()
            requests.clear()
            advanceUntilIdle()
            for (page in 0..2) {
                requests.submit("current", keys(page))
                advanceUntilIdle()
            }
            assertEquals(listOf("IllegalStateException", "OutOfMemoryError", "current"), result)
        }
    }

    @Test fun roleChangeMayPublishButAnotherEpochOrDetachedWindowMayNot() = runTest {
        val callbacks = mutableListOf<() -> Unit>()
        val renders = mutableListOf<List<Int>>()
        val paints = mutableListOf<String>()
        val requests = TileRequests<String>(StandardTestDispatcher(testScheduler),{ _,batch,ready ->
            renders += batch.map { it.page }
            callbacks += ready
            awaitCancellation()
        },{ paints += it },{ _,e -> throw e })
        val next = PdfTileKey(11,600,840,0,0,true)
        val current = next.copy(page=10)
        requests.submit("doc",listOf(current,next))
        runCurrent()
        requests.submit("doc",listOf(next,current))
        runCurrent()
        assertEquals(listOf(listOf(10,11)),renders)
        requests.submit("doc",listOf(next))
        runCurrent()
        // A draw for page 11 just finished in the old batch. The cache accepted it.
        callbacks.first()()
        runCurrent()
        assertEquals(listOf("doc"),paints)
        requests.submit("doc",listOf(next),generation=1)
        runCurrent()
        callbacks.first()()
        callbacks[1]()
        runCurrent()
        assertEquals(1,paints.size)
        callbacks.last()()
        runCurrent()
        assertEquals(2,paints.size)
        requests.clear()
        requests.submit("doc",listOf(next),generation=1)
        runCurrent()
        callbacks[2]()
        runCurrent()
        requests.close()
        callbacks.last()()
        advanceUntilIdle()
        assertEquals(2,paints.size)
    }

    @Test fun settlementWaitsForVisiblePagesThenDetailsBeforeReadingNeighbours() = runTest {
        val events = mutableListOf<Pair<Long,String>>()
        val a = PdfTileKey(11,600,840,0,0,true)
        val more = listOf(12,10,13,9).map { a.copy(page=it) }
        TileRequests<String>(StandardTestDispatcher(testScheduler),{ _,batch,ready ->
            when (batch) {
                listOf(a) -> { events += currentTime to "visible"; delay(112) }
                keys(11) -> { events += currentTime to "sharp"; delay(20) }
                more -> events += currentTime to "read"
                else -> fail(batch.toString())
            }
            ready()
        },{}, { _,e -> throw e }).use { requests ->
            requests.submit("doc",listOf(a)+keys(11),more)
            advanceTimeBy(95)
            assertEquals(listOf(0L to "visible"),events)
            advanceUntilIdle()
            assertEquals(listOf(0L to "visible",112L to "sharp",132L to "read"),events)
            events.clear()
            // Even coarse/preview-only plans must not start background work during a pan.
            repeat(30) { i ->
                requests.submit("doc",listOf(a),more,ViewportTransform(2f,Vec2(0f,-i*.125f)))
                advanceTimeBy(8)
            }
            assertTrue(events.isEmpty())
            advanceUntilIdle()
            assertEquals("read",events.single().second)
            assertTrue(events.single().first-132-29*8 in 60L..90L)
        }
    }

    @Test fun previewFailureClearsPendingDetailAndAllowsOnlyAnExplicitRetry() = runTest {
        val events = mutableListOf<String>()
        val a = PdfTileKey(11,600,840,0,0,true)
        TileRequests<String>(StandardTestDispatcher(testScheduler),{ _,batch,ready ->
            if (events.isEmpty()) throw OutOfMemoryError("synthetic")
            events += if (batch.single().preview) "visible" else "patch"
            ready()
        },{ events += "paint" }, { _,e -> events += e.javaClass.simpleName }).use { requests ->
            requests.submit("doc",listOf(a)+keys(11))
            advanceUntilIdle()
            assertEquals(listOf("OutOfMemoryError"),events)
            requests.submit("doc",listOf(a)+keys(11))
            advanceUntilIdle()
            assertEquals(listOf("OutOfMemoryError","visible","paint","patch","paint"),events)
        }
    }

    @Test fun aPeerCanRetireTheGenerationBeforeThisViewGetsItsUpdate() = runTest {
        var epoch = 0L
        val events = mutableListOf<String>()
        val first = PdfTileKey(11,600,840,0,0,true)
        TileRequests<String>(StandardTestDispatcher(testScheduler),{ _,batch,ready ->
            events += if (batch.first().preview) "visible" else "crop"
            delay(12)
            ready()
            if (epoch==1L) throw OutOfMemoryError("old renderer")
        },{ events += "paint" },{ _,_ -> events += "failure" },
            current={ _,id -> id==epoch }).use { requests ->
            requests.submit("doc",listOf(first)+keys(11))
            runCurrent()
            epoch = 1L
            advanceUntilIdle()
            assertEquals(listOf("visible"),events)
            epoch = 2L
            requests.submit("doc",listOf(first)+keys(11),generation=epoch)
            advanceUntilIdle()
            assertEquals(listOf("visible","visible","paint","crop","paint"),events)
        }
    }
}
