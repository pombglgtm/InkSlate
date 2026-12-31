package com.inkslate.pdf

import com.inkslate.canvas.*
import org.junit.Assert.*
import org.junit.Test

class MarginViewportTest {
    private val memory = PdfMemory(256,256L shl 20)
    private val original = PlannedPage("p",7,600f,800f)
    private val expanded = original.copy(margins=PageMargins(300f,900f,400f,1200f))

    @Test fun paperOnlyNeverRequestsEvenAPreviewAndTheBaseEdgeIsHalfOpen() {
        for (offset in listOf(Vec2(0f,0f),Vec2(-200f,-200f),Vec2(-3600f,-2350f),Vec2(-1500f,-4800f))) {
            val viewport = expanded.viewport(ViewportTransform(4f,offset),1000,1400)
            assertNull(viewport)
            assertTrue(memory.plan(listOfNotNull(viewport),1000,1400,PdfQuality.ULTRA).isEmpty())
        }
        val edge = checkNotNull(expanded.viewport(ViewportTransform(4f,Vec2(-201f,-201f)),1000,1400))
        assertEquals(1.0,edge.area(1000,1400),0.0)
        assertNull(expanded.copy(sourcePdfPageIndex=null).viewport(ViewportTransform(),1000,1400))
    }

    @Test fun movingBaseOriginAndCameraTogetherPreservesEveryQualityAndRingPlan() {
        for (scale in listOf(.5f,1.92f,4.08f,5.45f)) {
            val view = ViewportTransform(scale,Vec2(-31f,-70f))
            val camera = view.pan(Vec2(-300f,-400f)*scale)
            val plain = checkNotNull(original.viewport(view,930,740))
            val framed = checkNotNull(expanded.viewport(camera,930,740))
            assertEquals(plain,framed)
            for (quality in PdfQuality.entries) {
                fun layout(item: PdfViewport) = memory.layout(listOf(item),930,740,quality,12,0,memory.detail,Vec2(1f,-2f))
                assertEquals(layout(plain),layout(framed))
                assertTrue(layout(framed).visible.isNotEmpty())
            }
        }
    }
}
