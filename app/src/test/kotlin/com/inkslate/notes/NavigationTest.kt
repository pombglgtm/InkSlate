package com.inkslate.notes

import com.inkslate.canvas.Vec2
import org.junit.Assert.*
import org.junit.Test

class NavigationTest {
    private val paper = Vec2(840f,1188f)
    private val portrait = Vec2(1000f,1600f)
    private val zero = Vec2(0f,0f)
    private val layout = PageLayout(portrait,paper,16f,true,9)

    @Test fun pinchKeepsPagePointUnderMovingCentroid() {
        val at = Vec2(510f,610f)
        val delta = Vec2(-18f,24f)
        val view = layout.fit(5)
        val (index,zoomed) = layout.navigate(5,view,at,delta,2f)
        assertEquals(5,index)
        val projected = zoomed.screen(view.world(at))
        assertEquals(at.x+delta.x,projected.x,.001f)
        assertEquals(at.y+delta.y,projected.y,.001f)
    }

    @Test fun verticalReanchoringPreservesPositionAndClampsAtBookEnds() {
        val start = layout.fit(0)
        val shift = Vec2(0f,-layout.stride(start))
        val (page,next) = layout.navigate(0,start,zero,shift,1f)
        assertEquals(1,page)
        assertEquals(start.offset.y,next.offset.y,.001f)
        val (last,bottom) = layout.navigate(page,next,zero,shift*100f,1f)
        assertEquals(9,last)
        assertEquals(portrait.y-16f,bottom.screen(paper).y,.002f)
        val (first,top) = layout.navigate(last,bottom,zero,shift*(-100f),1f)
        assertEquals(0,first)
        assertEquals(16f,top.offset.y,.002f)
    }

    @Test fun wideShortPageRetainsRequestedPageAndHorizontalModeDoesNotScrollAcrossPages() {
        val strip = PageLayout(portrait,Vec2(1280f,720f),16f,true,10)
        for (i in 1..9) assertEquals(i,strip.navigate(i,strip.fit(i),zero,zero,1f).first)
        val horizontal = PageLayout(portrait,paper,16f,false,9)
        val fit = horizontal.fit(4)
        assertEquals(4 to fit,horizontal.navigate(4,fit,zero,Vec2(-400f,-3000f),.1f))
    }

    @Test fun reflowPreservesFitOrZoomedFocusAcrossRotation() {
        val landscape = PageLayout(Vec2(1600f,1000f),paper,16f,true,9)
        val before = layout.fit(4)
        assertEquals(landscape.fit(4),landscape.reflow(4,portrait,before))
        val zoom = before.zoom(2f,portrait*.5f)
        val after = landscape.reflow(4,portrait,zoom)
        val focus = after.world(landscape.window*.5f)
        val original = zoom.world(portrait*.5f)
        assertEquals(original.x,focus.x,.01f)
        assertEquals(original.y,focus.y,.01f)
    }

    @Test fun onlyShortSimultaneousTapsUndoAndRedo() {
        for (n in 2..3) {
            val taps = TapSequence(8)
            taps.reset(100)
            repeat(n) { taps.down(it,Vec2(it*30f,20f),it+1) }
            taps.track(1,Vec2(32f,21f))
            assertEquals(n,taps.tapCount(280))
            assertEquals(0,taps.tapCount(500))
            taps.track(1,Vec2(60f,20f))
            taps.track(1,Vec2(30f,20f))
            assertEquals(0,taps.tapCount(320))
        }
    }

    @Test fun repeatedContactsDuringOneGestureDoNotBecomeTap() {
        val taps = TapSequence(10)
        taps.reset(300)
        taps.down(0,zero,1)
        taps.down(1,zero,2)
        taps.down(2,zero,2)
        assertEquals(0,taps.tapCount(400))
    }
}
