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
            queue.page(thumb) {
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
            queue.foreground { repeat(10) { draw("tile$it", false) } }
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
            queue.foreground { queue.page(false) { awaitCancellation() } }
        }
        val thumb = async(start = CoroutineStart.UNDISPATCHED) { queue.page(true) { "thumbnail" } }
        assertFalse(thumb.isCompleted)
        busy.cancelAndJoin()
        assertEquals("thumbnail", withTimeout(3000) { thumb.await() })
        val failure = runCatching { queue.foreground { queue.page(false) { error("raster failed") } } }
        assertEquals("raster failed", failure.exceptionOrNull()?.message)
        assertEquals("released", withTimeout(3000) { queue.page(true) { "released" } })
    }
}
