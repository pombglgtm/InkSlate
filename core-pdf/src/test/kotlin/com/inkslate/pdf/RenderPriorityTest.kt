package com.inkslate.pdf

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class RenderPriorityTest {
    @Test fun waitingThumbnailsYieldToAllVisibleTilesAndOnlyOnePageCanOpen() = runBlocking {
        val queue = PdfRenderQueue()
        val order = mutableListOf<String>()
        val gate = CompletableDeferred<Unit>()
        var pages = 0
        suspend fun draw(label: String, thumb: Boolean, wait: Boolean = false) {
            queue.page(if (thumb) PdfPriority.BACKGROUND else PdfPriority.VISIBLE) {
                assertEquals(0, pages++)
                try {
                    order.add(label)
                    if (wait) gate.await()
                    yield()
                    assertEquals(1, pages)
                } finally { pages-- }
            }
        }
        val first = launch(start = CoroutineStart.UNDISPATCHED) { draw("active", true, true) }
        val pending = List(8) { i ->
            launch(start = CoroutineStart.UNDISPATCHED) { draw("thumb$i", true) }
        }
        val viewport = launch(start = CoroutineStart.UNDISPATCHED) {
            queue.batch(PdfPriority.VISIBLE) { repeat(10) { draw("tile$it", false) } }
        }
        assertEquals(listOf("active"), order)
        pending[2].cancel()
        gate.complete(Unit)
        withTimeout(3000) { first.join(); viewport.join(); pending.joinAll() }
        assertEquals(listOf("active") + List(10) { "tile$it" }, order.take(11))
        assertEquals(18, order.size)
        assertFalse("thumb2" in order)
        assertEquals(0, pages)
    }

    @Test fun cancellationAndFailedPageAlwaysReleasePriority() = runBlocking {
        val queue = PdfRenderQueue()
        val busy = launch(start = CoroutineStart.UNDISPATCHED) {
            queue.batch(PdfPriority.VISIBLE) { queue.page(PdfPriority.VISIBLE) { awaitCancellation() } }
        }
        val thumb = async(start = CoroutineStart.UNDISPATCHED) { queue.page(PdfPriority.BACKGROUND) { "thumbnail" } }
        assertFalse(thumb.isCompleted)
        busy.cancelAndJoin()
        assertEquals("thumbnail", withTimeout(3000) { thumb.await() })
        val failure = runCatching { queue.batch(PdfPriority.VISIBLE) { queue.page(PdfPriority.VISIBLE) { error("raster failed") } } }
        assertEquals("raster failed", failure.exceptionOrNull()?.message)
        assertEquals("released", withTimeout(3000) { queue.page(PdfPriority.BACKGROUND) { "released" } })
    }

    @Test fun visibleWinsAtTheNextNativeBoundaryAndEveryLowerRankWaitsItsTurn() = runBlocking {
        val queue = PdfRenderQueue()
        val gate = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        val active = launch(start=CoroutineStart.UNDISPATCHED) {
            queue.page(PdfPriority.BACKGROUND) { order += "already running"; gate.await() }
        }
        // Deliberately enqueue in reverse priority order, including a suspended
        // background contender that entered the mutex wait list before all jobs.
        val waiting = PdfPriority.entries.reversed().map { rank ->
            launch(start=CoroutineStart.UNDISPATCHED) {
                queue.batch(rank) {
                    repeat(3) { i -> queue.page(rank) { order += "$rank$i"; yield() } }
                }
            }
        }
        val index = launch(start=CoroutineStart.UNDISPATCHED) {
            queue.awaitTurn(PdfPriority.BACKGROUND)
            order += "index"
        }
        assertEquals(listOf("already running"),order)
        gate.complete(Unit)
        withTimeout(3000) { active.join(); waiting.joinAll(); index.join() }
        println("PRIORITY order=$order")
        val renders = PdfPriority.entries.flatMap { rank -> List(3) { "$rank$it" } }
        assertEquals(listOf("already running")+renders,order.filterNot { it=="index" })
        assertTrue(order.indexOf("index")>order.indexOf("PREFETCH2"))
    }

    @Test fun aCancelledOrFailedBatchCannotStrandTheIndexOrAThumbnail() = runBlocking {
        val queue = PdfRenderQueue()
        for (rank in PdfPriority.entries.dropLast(1)) {
            val active = launch(start=CoroutineStart.UNDISPATCHED) { queue.batch(rank) { awaitCancellation() } }
            val index = async(start=CoroutineStart.UNDISPATCHED) { queue.awaitTurn(PdfPriority.BACKGROUND) }
            assertFalse(index.isCompleted)
            active.cancelAndJoin()
            withTimeout(3000) { index.await() }
            val failure = runCatching { queue.batch(rank) { queue.page(rank) { throw OutOfMemoryError() } } }
            assertTrue(failure.exceptionOrNull() is OutOfMemoryError)
            assertEquals(1,withTimeout(3000) { queue.page(PdfPriority.BACKGROUND) { 1 } })
        }
    }
}
