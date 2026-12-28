package com.inkslate.storage

import com.inkslate.canvas.PageScene
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class PageWriterTest {
    private val a = PageScene("a",500f,500f)
    @Test fun debounceKeepsKeysIsolated() = runTest {
        val events = mutableListOf<Pair<String,PageScene>>()
        val writer = PageWriter(this,{ doc,p -> events.add(doc to p) },{ throw it })
        writer.dirty("one",a)
        writer.dirty("two",a)
        val b = a.copy(width = 600f)
        writer.dirty("one",b)
        advanceTimeBy(300)
        assertTrue(events.isEmpty())
        advanceUntilIdle()
        assertEquals(listOf("one" to b,"two" to a),events)
    }
    @Test fun newerRevisionSurvivesConcurrentFlush() = runTest {
        val gate = CompletableDeferred<Unit>()
        val events = mutableListOf<PageScene>()
        val writer = PageWriter(this,{ _,p -> gate.await(); events.add(p) },{ throw it })
        writer.dirty("doc",a)
        val first = writer.flush()
        runCurrent()
        val b = a.copy(width=900f)
        writer.dirty("doc",b)
        val second = writer.flush()
        runCurrent()
        gate.complete(Unit)
        assertTrue(first.await() && second.await())
        assertEquals(listOf(a,b),events)
    }
    @Test fun failureDoesNotDropPage() = runTest {
        var attempts = 0
        var failed = false
        val writer = PageWriter(this,{ _,_ -> if (++attempts == 1) error("disk full") },{ failed=true })
        writer.dirty("doc",a)
        assertFalse(writer.flush().await())
        assertTrue(failed)
        assertTrue(writer.flush().await())
        assertEquals(2,attempts)
    }
}
