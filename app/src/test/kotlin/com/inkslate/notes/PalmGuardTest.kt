package com.inkslate.notes

import com.inkslate.canvas.Vec2
import org.junit.Assert.*
import org.junit.Test

class PalmGuardTest {
    private val gate = PalmGuard(2f)
    private fun touch(t: Long,first: Boolean = true,major: Float = 168f,cancel: Boolean = false) =
        gate.allowTouch(first,t,major,cancel)

    @Test fun firstTouchAtBootAndOrdinaryLargeFingerAreAccepted() {
        assertTrue(touch(0))
        assertTrue(touch(1,false,240f))
        assertFalse(touch(2,false,240.1f))
        assertFalse(touch(3,false,50f))
        assertTrue(touch(4))
    }

    @Test fun hoveringSurvivesNewFingerDownThenExitStartsExactCooldown() {
        gate.hover(true,500)
        gate.hover(true,560)
        assertFalse(touch(5000))
        assertTrue(gate.hoverActive)
        gate.hover(false,5200)
        assertFalse(gate.hoverActive)
        assertFalse(touch(5549))
        assertFalse(touch(5550,false))
        assertFalse(touch(7000,false))
        assertTrue(touch(7001))
        gate.hover(false,7200)
        assertTrue(touch(7550))
    }

    @Test fun hoverDuringFingerStrokeRejectsRemainingTouchStreamEvenAfterTimeout() {
        assertTrue(touch(500))
        assertTrue(touch(510,false))
        gate.hover(true,511)
        assertFalse(touch(512,false))
        gate.hover(false,513)
        assertFalse(touch(900,false))
        assertTrue(touch(901))
    }

    @Test fun stylusCanTakeOverBlockedContactsAndLeavesFingersBlockedUntilNewDown() {
        assertFalse(touch(100,major=360f))
        gate.penDown(9,130)
        assertEquals(9,gate.penId)
        assertFalse(gate.hoverActive)
        gate.penEvent(440,0,0,false,false)
        assertEquals(440L,gate.lastStylusTimeMs)
        assertFalse(touch(445,false))
        assertEquals(9,gate.penId)
        gate.penEvent(460,0,0,true,false)
        assertNull(gate.penId)
        assertFalse(touch(809))
        assertFalse(touch(820,false))
        assertTrue(touch(821))
    }

    @Test fun cancellationAndLostWindowCannotReviveStalePointersOrLockOutTheNextGesture() {
        assertTrue(touch(1))
        assertFalse(touch(2,false,cancel=true))
        assertFalse(touch(3,false))
        assertTrue(touch(4))
        gate.penDown(8,12)
        gate.cancel(13)
        assertNull(gate.penId)
        assertFalse(touch(362))
        assertTrue(touch(363))
        gate.hover(true,470)
        gate.cancel(510,windowLost=true)
        assertFalse(gate.hoverActive)
        assertFalse(touch(860,false))
        assertTrue(touch(860))
        gate.cancel(900,windowLost=true)
        assertTrue(touch(901))
    }

    @Test fun aCancelledCompanionFingerKeepsTheTrackedPenButMissingOrCancelledNibAborts() {
        gate.penDown(7,120)
        assertEquals(PalmGuard.PenAction.SAMPLE,gate.penEvent(122,1,0,up=true,cancelled=true))
        assertEquals(7,gate.penId)
        assertEquals(PalmGuard.PenAction.FINISH,gate.penEvent(129,0,0,up=true,cancelled=false))
        assertNull(gate.penId)
        gate.penDown(8,150)
        assertEquals(PalmGuard.PenAction.CANCEL,gate.penEvent(155,0,0,up=true,cancelled=true))
        assertNull(gate.penId)
        gate.penDown(9,160)
        assertEquals(PalmGuard.PenAction.CANCEL,gate.penEvent(170,-1,0,up=false,cancelled=false))
        assertNull(gate.penId)
        assertFalse(touch(519))
        assertTrue(touch(520))
    }

    @Test fun staleTimesCannotShortenPenCooldown() {
        gate.penDown(1,400)
        gate.penEvent(510,0,0,false,false)
        gate.penEvent(490,0,0,true,false)
        assertFalse(touch(500))
        assertFalse(touch(850))
        assertTrue(touch(860))
    }

    @Test fun ordinaryOneTwoAndThreeFingerGesturesStillReachTapAndNavigationLogic() {
        val taps = TapSequence(8)
        for (count in 1..3) {
            taps.reset(100)
            for (id in 1..count) {
                assertTrue(touch(100L+id,first=id==1))
                taps.down(id,Vec2(id*40f,8f),id)
            }
            assertEquals(count,taps.tapCount(260))
            assertTrue(touch(270,false))
            taps.track(1,Vec2(100f,70f))
            assertTrue(taps.moved)
            assertEquals(0,taps.tapCount(275))
        }
    }
}
