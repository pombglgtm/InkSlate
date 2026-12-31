package com.inkslate.notes

import android.content.Context
import android.os.SystemClock
import android.view.MotionEvent
import android.view.MotionEvent.*
import com.inkslate.canvas.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

internal class StudySplitTest : StudyFixture() {
    @Test @Config(qualifiers="w1024dp-h840dp-mdpi")
    fun samePaneIdentitiesAcrossAxisSwitchAndTwelveMovesCommitOnlyAtFingerUp() {
        val a = openPdf()
        val b = duplicate(a)
        b.jump(2)
        settled()
        assertEquals(SplitOrientation.HORIZONTAL,space.orientation)
        ComposePanel { WorkspaceUi(space) }.use { panel ->
            val panes = panel.inkViews()
            assertEquals(2,panes.size)
            val cameras = space.visible.map { it.paneId }
            panel.click("更多")
            panel.click("切换上下分屏")
            assertEquals(SplitOrientation.VERTICAL,space.orientation)
            assertSame(SplitOrientation.VERTICAL,a.settings.splitOrientation)
            assertSame(SplitOrientation.VERTICAL,b.settings.splitOrientation)
            val prefs = app.getSharedPreferences("pens",Context.MODE_PRIVATE)
            InkSettings(prefs) {}.use { assertSame(SplitOrientation.VERTICAL,it.splitOrientation) }
            assertEquals(panes,panel.inkViews())
            panel.label("上下分屏")
            val heights = mutableListOf<Int>()
            panes.forEach { pane -> pane.addOnLayoutChangeListener { _,_,top,_,bottom,_,old,_,end ->
                if (bottom-top!=end-old) heights+=bottom-top
            } }
            val positions = IntArray(2)
            fun y(): Float {
                panes.last().getLocationInWindow(positions)
                return positions[1]-10f
            }
            val x = panel.root.width*.5f
            var down = SystemClock.uptimeMillis()
            fun send(action: Int,at: Float,horizontal: Float = x) {
                if (action==ACTION_DOWN) down=SystemClock.uptimeMillis()
                val event = MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,horizontal,at,0)
                try { panel.root.dispatchTouchEvent(event) } finally { event.recycle() }
                panel.idle()
            }
            val middle = y()
            send(ACTION_DOWN,middle)
            send(ACTION_MOVE,middle,x*.3f)
            panel.label("50% / 50%")
            repeat(12) { send(ACTION_MOVE,middle-18f*(it+1)) }
            panel.label("25% / 75%")
            assertTrue(heights.isEmpty())
            assertEquals(.5f,space.ratio,0f)
            send(ACTION_CANCEL,middle-216f)
            assertTrue(heights.isEmpty())
            assertEquals(.5f,space.ratio,0f)
            send(ACTION_DOWN,middle)
            send(ACTION_MOVE,middle-248f)
            send(ACTION_UP,middle-248f)
            panel.label("上下分屏") // Drive the host measurement before observing child layouts.
            assertEquals(.25f,space.ratio,0f)
            assertEquals(2,heights.size)
            send(ACTION_DOWN,y())
            send(ACTION_MOVE,middle+280f)
            assertEquals(2,heights.size)
            send(ACTION_UP,middle+280f)
            panel.label("上下分屏")
            assertEquals(.75f,space.ratio,0f)
            assertEquals(4,heights.size)
            println("Y drag moves=12 preview=0 layouts; two releases heights=$heights")
            assertEquals(panes,panel.inkViews())
            assertEquals(cameras,space.visible.map { it.paneId })
            assertEquals(listOf(0,2),space.visible.map { it.index })
            send(ACTION_DOWN,y())
            send(ACTION_MOVE,middle)
            space.switchOrientation()
            panel.idle()
            send(ACTION_UP,middle)
            assertEquals(.75f,space.ratio,0f)
            assertEquals(SplitOrientation.HORIZONTAL,space.orientation)
            assertEquals(panes,panel.inkViews())
        }
    }

    @Test @Config(qualifiers="w900dp-h480dp-mdpi")
    fun shortQuarterPaneKeepsAnActualDockAndItsSurfaceWhenTogglingOrientation() {
        val first = openPdf()
        duplicate(first)
        val current = space.current!!
        space.resize(if (current === first) .25f else .75f)
        space.switchOrientation()
        current.toggleZoom()
        ComposePanel { WorkspaceUi(space) }.use { panel ->
            panel.label("关闭放大窗")
            val views = panel.inkViews()
            assertEquals(3,views.size)
            val active = views.filter { current.life.peer(it)!=null }
            assertEquals(2,active.size)
            val heights = active.map { it.height }
            println("short vertical camera heights=$heights")
            assertTrue("heights=$heights",heights.all { it>=24 })
            assertTrue(active.all { it.width >= 256 })
            space.switchOrientation()
            panel.idle()
            panel.label("关闭放大窗")
            assertEquals(views,panel.inkViews())
            space.switchOrientation()
            panel.idle()
            panel.label("关闭放大窗")
            assertEquals(views,panel.inkViews())
            assertEquals(heights,active.map { it.height })
            panel.click("关闭放大窗")
            assertFalse(current.rich!!.zoom.enabled)
        }
    }

    @Test @Config(qualifiers="w900dp-h480dp-mdpi")
    fun shortPaneRightEdgeFingerScrubsOnlyOnRelease() {
        val first = openPdf()
        duplicate(first)
        val current = space.current!!
        space.switchOrientation()
        if (!current.continuous) { current.toggleLayout(); settled() }
        InkViewHarness(current,lifecycle=current.life).use { h ->
            h.resize(800,110)
            h.current.present()
            h.advance()
            h.event(500,ACTION_DOWN,false,330f to 80f)
            h.event(535,ACTION_MOVE,false,330f to 28f)
            h.event(700,ACTION_UP,false,330f to 28f)
            assertEquals(0,current.index)
            val count = current.completedJumps
            h.event(710,ACTION_DOWN,false,782f to 26f)
            h.event(730,ACTION_MOVE,false,782f to 102f)
            assertEquals(0,current.index)
            assertEquals(count,current.completedJumps)
            h.event(760,ACTION_UP,false,782f to 102f)
            settled()
            assertEquals(count+1,current.completedJumps)
            assertEquals(3,current.index)
        }
    }

    @Test fun axisChangeFinishesInkAndBothVeilsWaitForTheNewSurfaceTicket() {
        val a = openPdf()
        val b = duplicate(a)
        InkViewHarness(a,lifecycle=a.life).use { left ->
            InkViewHarness(b,lifecycle=b.life).use { right ->
                val windows = listOf(left,right)
                windows.forEach { it.current.present(); it.advance() }
                left.event(1000,ACTION_DOWN,true,130f to 185f)
                left.event(1010,ACTION_MOVE,true,250f to 185f)
                assertTrue(a.life.writing)
                space.switchOrientation()
                assertFalse(a.life.writing)
                assertTrue(a.active!!.scene.elements.single() is StrokeElement)
                assertSame(a.active!!.scene,b.active!!.scene)
                val old = windows.map { it.current }
                snapshotTestHeadroom(1080,800)
                windows.forEach { it.resize(1080,412,0) }
                left.advance(145)
                for ((i,window) in windows.withIndex()) {
                    assertNotSame(old[i],window.current)
                    assertTrue(old[i].released)
                    assertTrue(window.view.veil.isShown)
                    assertNotNull(window.view.veil.snapshot)
                    old[i].present()
                    assertTrue(window.view.veil.isShown)
                    window.current.present()
                }
                left.advance(100)
                assertTrue(windows.all { !it.view.veil.isShown })
            }
        }
    }
}
