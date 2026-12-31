package com.inkslate.notes

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class PageAnnotationsTest {
    @Test fun oneScanSurvivesFilterChangesAndCannotUndoAnEraseInsertOrDeletion() = runBlocking {
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        val index = PageAnnotations(this) {
            calls++
            reading.complete(Unit)
            release.await()
            setOf("page-1","erased","removed")
        }
        repeat(100) { index.start() }
        reading.await()
        index.update("erased",false)
        index.update("removed",false)
        index.update("new",true)
        release.complete(Unit)
        yield()
        assertTrue(index.ready)
        repeat(100) { index.start() }
        assertEquals(1,calls)
        assertTrue("new" in index && "page-1" in index)
        assertFalse("erased" in index || "removed" in index)
        index.update("page-1",false)
        assertFalse("page-1" in index)
        index.update("page-1",true)
        assertTrue("page-1" in index)
    }

    @Test fun aFailedScanCannotPublishAnIncompleteUnionAndRetryKeepsLocalChanges() = runBlocking {
        var attempts = 0
        val index = PageAnnotations(this) {
            if (attempts++ == 0) error("synthetic failure")
            setOf("old","unaffected")
        }
        index.update("old",false)
        index.update("new",true)
        index.start()
        yield()
        assertFalse(index.ready)
        assertEquals("synthetic failure",index.error)
        index.start()
        yield()
        assertTrue(index.ready)
        assertNull(index.error)
        assertTrue("new" in index && "unaffected" in index)
        assertFalse("old" in index)
    }
}
