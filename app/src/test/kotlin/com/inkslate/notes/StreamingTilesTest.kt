package com.inkslate.notes

import com.inkslate.canvas.Vec2
import com.inkslate.canvas.ViewportTransform
import com.inkslate.pdf.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StreamingTilesTest {
    @Test fun detailStartsAndNotifiesBetweenPinchSamplesWithoutCancellingOverlappingWork() = runTest {
        val memory = PdfMemory(256,Long.MAX_VALUE)
        val starts = mutableListOf<Long>()
        val paints = mutableListOf<Long>()
        val pages = mutableListOf<Int>()
        var cancelled = 0
        var finished = 0
        var first: PdfTileKey? = null
        val requests = TileRequests<String>(StandardTestDispatcher(testScheduler),{ _,keys,notify ->
            if (keys.first().preview) pages += keys.first().page
            else {
                starts += currentTime
                if (first==null) first = keys.first()
                try { delay(29) }
                catch (failure: CancellationException) { cancelled++; throw failure }
                finished++
                notify()
            }
        },{ paints += currentTime },{ _,e -> throw e })
        requests.use {
            val frames = mutableListOf<List<PdfTileKey>>()
            repeat(30) { i ->
                val scale = if (i<10) 3f else if (i<20) 5f else 8f
                val tr = ViewportTransform(scale,Vec2(-120f-i*2f,-60f-i*.375f))
                val keys = memory.plan(listOf(PdfViewport(1,595f,842f,tr)),800,540,PdfQuality.HIGH)
                frames += keys
                requests.submit("A",keys)
                advanceTimeBy(8)
            }
            println("STREAM moves=30 elapsed=$currentTime starts=$starts completions=$finished paints=$paints cancels=$cancelled")
            assertEquals(listOf(1),pages)
            assertTrue(starts.containsAll(listOf(0L,80L,160L)))
            assertTrue(paints.first() in 29L..30L)
            assertTrue(finished>=3)
            assertEquals(0,cancelled)
            assertTrue(frames.take(4).all { first in it })
        }
    }

    @Test fun previewAndNeighbourReentryDoNotRestartAnUnchangedDetailBatch() = runTest {
        val plan = PdfMemory(192,Long.MAX_VALUE).plan(listOf(
            PdfViewport(0,595f,842f,ViewportTransform(3f))),300,200,PdfQuality.HIGH)
        val page = plan.single { it.preview }
        val edge = page.copy(page=1)
        val next = page.copy(page=2)
        val other = page.copy(page=3)
        val detail = plan.filterNot { it.preview }
        val starts = mutableListOf<List<PdfTileKey>>()
        val completions = mutableListOf<List<PdfTileKey>>()
        TileRequests<String>(StandardTestDispatcher(testScheduler),{ _,keys,notify ->
            starts += keys
            delay(when (keys) { detail -> 40L; listOf(page) -> 0L; else -> 10L })
            completions += keys
            notify()
        },{}, { _,e -> throw e }).use { requests ->
            fun submit(keys: List<PdfTileKey>,read: PdfTileKey = next) {
                requests.submit("doc",keys,listOf(read))
                runCurrent()
            }
            submit(plan)
            // An edge preview disappears and returns while the same P2 is running.
            submit(plan+edge)
            submit(plan)
            submit(plan+edge)
            advanceTimeBy(41)
            assertEquals(listOf(listOf(page),listOf(edge),detail),completions)
            assertEquals(listOf(next),starts.last())
            // P3 also changes twice before its first load can finish.
            submit(plan+edge,other)
            submit(plan+edge)
            advanceUntilIdle()
            assertEquals(listOf(listOf(page),detail,listOf(edge),listOf(edge),
                listOf(next),listOf(other),listOf(next)),starts)
            assertEquals(listOf(listOf(page),listOf(edge),detail,listOf(next)),completions)
        }
    }

    @Test fun anEdgePageJoiningAndLeavingCannotStarveTheStillVisiblePreview() = runTest {
        val memory = PdfMemory(256,Long.MAX_VALUE)
        val seen = mutableListOf<Pair<Int,Long>>()
        val finished = mutableListOf<Pair<Int,Long>>()
        val notices = mutableListOf<Long>()
        val p1 = PdfViewport(1,595f,842f,ViewportTransform(2f,Vec2(0f,-1450f)))
        val p2 = p1.copy(page=2,transform=ViewportTransform(2f,Vec2(0f,246f)))
        TileRequests<String>(StandardTestDispatcher(testScheduler),{ _,batch,publish ->
            for (key in batch.filter { it.preview }) {
                seen += key.page to currentTime
                delay(100)
                finished += key.page to currentTime
                publish()
            }
        },{ notices += currentTime },{ _,e -> throw e }).use { requests ->
            for (i in 0..10) {
                val pages = if (i%2==0) listOf(p1) else listOf(p1,p2)
                val keys = memory.plan(pages,600,320,PdfQuality.HIGH)
                requests.submit("pdf",keys)
                advanceTimeBy(8)
            }
            advanceTimeBy(20)
            runCurrent()
            println("P1_EDGE starts=$seen complete=$finished invalidations=$notices")
            assertEquals(listOf(1 to 0L),seen.filter { it.first==1 })
            assertEquals(listOf(1 to 100L),finished)
            assertEquals(listOf(100L),notices)
        }
    }

}
