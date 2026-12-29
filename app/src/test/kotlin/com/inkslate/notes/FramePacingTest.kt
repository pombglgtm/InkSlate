package com.inkslate.notes

import org.junit.Assert.*
import org.junit.Test

class FramePacingTest {
    @Test fun penCommitThenZoomAndTileBurstKeepsOnlyLastFrameUntilPresentation() {
        val frames = FrameInvalidation()
        frames.invalidate(commit = true)
        val stroke = requireNotNull(frames.begin(1, false))
        assertTrue(stroke.commit)
        repeat(2000) {
            frames.invalidate()
            assertNull(frames.begin(it + 2, true))
        }
        assertFalse(frames.presented(stroke.id - 1))
        assertTrue(frames.presented(stroke.id))
        val zoom = requireNotNull(frames.begin(2001, true))
        assertFalse(zoom.commit)
        assertFalse(frames.presented(stroke.id))
        assertTrue(frames.presented(zoom.id))
        assertFalse(frames.request(2001, true, false))
        assertNull(frames.begin(2001, true))
    }

    @Test fun latePenCommitsSurviveConflationAndOldSurfaceCannotConsumeNewWork() {
        val frames = FrameInvalidation()
        frames.invalidate()
        val first = requireNotNull(frames.begin(5, false))
        frames.invalidate(commit = true)
        frames.invalidate(commit = true)
        frames.invalidate()
        assertTrue(frames.presented(first.id))
        val ink = requireNotNull(frames.begin(7, false))
        assertTrue(ink.commit)
        frames.replaceSurface()
        assertFalse(frames.presented(ink.id))
        val replacement = requireNotNull(frames.begin(7, false))
        assertNotEquals(ink.id, replacement.id)
        assertFalse(replacement.commit)
        assertTrue(frames.presented(replacement.id))
    }

    @Test fun recoveryIsBoundedAndStaleCallbacksCannotTriggerAnotherRebuild() {
        val recovery = RenderRecovery()
        val first = recovery.generation
        assertEquals(Recovery.REBUILD, recovery.fail(first, 100L))
        assertEquals(Recovery.IGNORE, recovery.fail(first, 101L))
        assertEquals(Recovery.REBUILD, recovery.fail(recovery.generation, 200L))
        assertEquals(Recovery.PAUSE, recovery.fail(recovery.generation, 300L))
        repeat(100) { assertEquals(Recovery.IGNORE, recovery.fail(first, 400L)) }
        recovery.restart()
        assertEquals(Recovery.REBUILD, recovery.fail(recovery.generation, 401L))
        assertEquals(Recovery.REBUILD, recovery.fail(recovery.generation, 420L))
        assertEquals(Recovery.REBUILD, recovery.fail(recovery.generation, 15_000L))
    }
}
