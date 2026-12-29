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
    private fun keys(page: Int) = listOf(PdfTileKey(page, 800, 1200, 0, 0, true))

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
}
