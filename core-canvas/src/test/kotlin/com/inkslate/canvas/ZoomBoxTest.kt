package com.inkslate.canvas

import kotlin.test.*

class ZoomBoxTest {
    @Test fun windowCornersAndStylusSamplesMapBackToTheSamePageAtEveryScale() {
        for (scale in listOf(.015f,.15f,1f,4.6252f,12f)) {
            val main = ViewportTransform(scale,Vec2(230.375f,180.625f),extended=true)
            val size = Vec2(1200f,430f)
            val zoom = ZoomBox(Vec2(-95.5f,220.25f),3f)
            val view = zoom.transform(main,size)
            assertEquals(scale*3,view.scale,.0001f)
            val frame = zoom.target(main,size)
            assertTrue((frame.center-main.screen(zoom.center)).length() < .002f)
            assertEquals(400f,frame.width,.002f)
            for (p in listOf(Vec2(0f,0f),size*.5f,size,Vec2(199.7f,75.625f))) {
                val actual = main.screen(view.world(p))
                val expected = Vec2(frame.l,frame.t)+p*(1f/3f)
                assertTrue((actual-expected).length() < .004f)
            }
        }
    }

    @Test fun dragResizeAdvanceAndNewlinePreserveTheLeftMarginAcrossZoomWindows() {
        val main = ViewportTransform(2f,Vec2(10f,20f))
        val size = Vec2(1200f,450f)
        val start = ZoomBox(Vec2(100f,100f),3f)
        val moved = start.moveBy(Vec2(-40f,32f),main)
        assertEquals(Vec2(80f,116f),moved.center)
        val next = moved.step(1,main,size)
        assertEquals(moved,next.step(-1,main,size))
        assertTrue(next.center.x-moved.center.x in 145f..190f)
        val line = next.step(0,main,size)
        assertEquals(moved.center.x,line.center.x,.01f)
        assertTrue(line.center.y > moved.center.y+35)
        assertTrue(start.resized(4f).target(main,size).width < start.target(main,size).width)
        val clamped = moved.constrain(Vec2(300f,180f),main,size)
        assertTrue(clamped.center.x >= 100f)
    }
}
