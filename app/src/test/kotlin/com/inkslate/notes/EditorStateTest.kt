package com.inkslate.notes

import com.inkslate.canvas.*
import org.junit.Assert.*
import org.junit.Test

class EditorStateTest {
    private val frames = FrameInvalidation()

    @Test fun cancelledStrokePublishesLatestPageLoadAndDarkModeWithoutAnotherUpdate() {
        frames.submitted(4,false)
        assertFalse(frames.request(5,false,true))
        assertFalse(frames.request(6,true,true))
        assertTrue(frames.pendingRedraw)
        // The same request must still return true until submission actually happens.
        assertTrue(frames.request(6,true,false))
        assertTrue(frames.request(6,true,false))
        frames.submitted(6,true)
        assertFalse(frames.pendingRedraw)
        assertFalse(frames.request(6,true,false))
        assertTrue(frames.request(6,false,false))
    }

    @Test fun reflowOrHiddenSelectionInvalidatesEvenWithoutAVersionChange() {
        frames.submitted(20,false)
        frames.invalidate()
        assertFalse(frames.request(20,false,true))
        assertTrue(frames.request(20,false,false))
        frames.submitted(20,false)
        assertFalse(frames.request(20,false,false))
        frames.invalidate()
        frames.submitted(21,true)
        assertFalse(frames.request(21,true,false))
    }

    @Test fun finalCommitConsumesPendingUpdatesAndDoesNotLoseLaterLoads() {
        assertTrue(frames.request(0,false,false))
        frames.submitted(0,false)
        assertFalse(frames.request(0,true,true))
        frames.submitted(1,true)
        assertFalse(frames.request(1,true,false))
        assertTrue(frames.request(2,true,false))
    }

    @Test fun widthTicksAndLegacyFavoritesUseTheSameHalfUnitPrecision() {
        val p = Preset(width=3.32f)
        val box = PenBox(preset=p,favorites=listOf(p,p.copy(width=3.74f),
            p.copy(color=-1),p.copy(brush=BrushType.LASER),p.copy(width=4f))).normalized()
        assertEquals(3.5f,box.preset.width,0f)
        assertEquals("3.5",widthLabel(box.preset.width))
        assertEquals("4",widthLabel(4.249f))
        assertEquals(4,box.favorites.size)
        assertEquals(box,box.normalized())
        assertEquals(1f,quantizeWidth(.1f),0f)
        assertEquals(48f,quantizeWidth(65f),0f)
        assertEquals(95,(0..94).map { widthLabel(1+it*.5f) }.distinct().size)
        assertThrows(IllegalArgumentException::class.java) { quantizeWidth(Float.NaN) }
    }

    @Test fun clippedGridStartsInsidePaperAndExcludesFarBorder() {
        assertEquals(1..9,templateTicks(-400f,440f,320f))
        assertEquals(1..10,templateTicks(0f,340f,321f))
        assertTrue(templateTicks(0f,18f,256f).isEmpty())
        assertEquals(4..5,templateTicks(128.2f,181f,640f))
    }
}
