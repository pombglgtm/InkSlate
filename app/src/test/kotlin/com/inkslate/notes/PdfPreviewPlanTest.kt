package com.inkslate.notes

import com.inkslate.canvas.*
import com.inkslate.pdf.*
import org.junit.Assert.*
import org.junit.Test

class PdfPreviewPlanTest {
    @Test fun movingFromNeighbourToAnchorOrZoomDockRetainsTheSamePreview() {
        var changed = 0
        for (heap in listOf(96,128,192,256,384,512)) for (pressure in 0..2) {
            val memory = PdfMemory(heap,Long.MAX_VALUE)
            val anchor = PdfViewport(10,595f,842f,ViewportTransform(2f))
            val edge = anchor.copy(page=11,transform=ViewportTransform(2f,Vec2(0f,1696.25f)))
            val next = anchor.copy(page=11)
            val zoom = next.copy(transform=ViewportTransform(7f,Vec2(-24.5f,-400.375f)))
            fun key(share: Int,vararg views: PdfViewport) =
                memory.plan(views.toList(),1400,1720,PdfQuality.HIGH,pressure=pressure,thirds=share)
                    .single { it.preview && it.page == 11 }
            val keys = listOf(key(3,anchor,edge),key(3,next,anchor),key(3,next),key(2,zoom),key(1,zoom))
            if (pressure == 0) println("ROLE heap=$heap sizes="+keys.joinToString(",") { "${it.width}x${it.height}" })
            if (keys.distinct().size != 1) changed++
            assertTrue(keys.all { it.bytes <= memory.inFlight })
        }
        assertEquals(0,changed)
    }

    @Test fun compareRetinaCoverageAtAllHeapTiersForAllFortyFourScreenGeometries() {
        val cases = readings()
        assertEquals(44,cases.size)
        for (heap in listOf(192,256,384,512)) for (quality in PdfQuality.entries) {
            val memory = PdfMemory(heap,Long.MAX_VALUE)
            val rows = cases.map { reading ->
                val views = reading.pages.sortedBy { kotlin.math.abs(it.index-2) }
                    .map { PdfViewport(it.index,it.paper.x,it.paper.y,it.tr) }
                val keys = memory.plan(views,reading.window.x.toInt(),reading.window.y.toInt(),quality)
                assertTrue(keys.filterNot { it.preview }.sumOf { it.bytes } <= memory.detail)
                assertTrue(keys.filter { it.preview }.sumOf { it.bytes } <= memory.previews)
                assertTrue(keys.all { it.bytes <= memory.inFlight })
                views.joinToString("") { view ->
                    val blocks = keys.filterIsInstance<PdfPatch>().filter { it.page == view.page }
                    if (blocks.isEmpty()) "0" else {
                        val density = blocks.minOf { it.width.toFloat()/it.destination.width }
                        assertTrue(blocks.all { it.height.toFloat()/it.destination.height == density })
                        if (heap==512) assertEquals(quality.density,density,0f)
                        (2*density).toInt().toString()
                    }
                }
            }
            println("DENSITY $heap $quality ${rows.joinToString(",")}")
        }
    }

    @Test fun bothSmallSplitPanesKeepTheirOriginalPrimaryPatchDensity() {
        val observed = mutableListOf<Float>()
        fun checkPane(heap: Int,w: Int,h: Int,scale: Float,x: Float,y: Float,quality: PdfQuality) {
            val memory = PdfMemory(heap,heap.toLong() shl 20)
            val view = PdfViewport(10,595f,842f,ViewportTransform(scale,Vec2(x,y)))
            val keys = memory.plan(listOf(view),w,h,quality)
            val patches = keys.filterIsInstance<PdfPatch>()
            val density = patches.minOf { it.width.toFloat()/it.destination.width }
            observed += density
            assertTrue(patches.all { it.height.toFloat()/it.destination.height == density })
            println("SPLIT heap=$heap surface=${w}x$h request=$quality detail=${memory.detail} " +
                "allocated=${patches.sumOf { it.bytes }} density=$density")
        }
        checkPane(96,1509,1400,4.9109244f,-706.875f,140.375f,PdfQuality.HIGH)
        checkPane(128,1003,1592,3.210084f,-453.87506f,159.57501f,PdfQuality.ULTRA)
        assertEquals(listOf(1.5f,2f),observed)
    }

    @Test fun anOversizedNeighbourCannotSpendTheLastVisibleEdgesDetailBudget() {
        val paper = Vec2(595f,842f)
        val strip = PageStrip(List(9) { paper })
        // First sheet is the anchor. The next sheet cannot fit even at 1x. Both of the
        // thin outer edges must keep their own patches when a coarse layer is considered.
        fun checkEdges(heap: Int, w: Int, gap: Float, minimum: Float) {
            val window = Vec2(w.toFloat(),2800f)
            val layout = PageLayout(window,paper,gap,true,8,strip)
            val fit = layout.fit(4)
            val (anchor,tr) = layout.navigate(4,fit,window*.5f,Vec2(-.375f,-1119.625f-fit.offset.y),1f)
            assertEquals(6,anchor)
            val views = listOf(6,5,7,4).map { PdfViewport(it,paper.x,paper.y,layout.relative(anchor,it,tr)) }
            val memory = PdfMemory(heap,Long.MAX_VALUE)
            val keys = memory.plan(views,w,2800,PdfQuality.HIGH,thirds=2)
            val blocks = keys.filterIsInstance<PdfPatch>().groupBy { it.page }
            assertTrue(keys.filterNot { it.preview }.sumOf { it.bytes } <= memory.detail*2/3)
            assertEquals(1,keys.filter { it.preview }.map { it.width to it.height }.distinct().size)
            assertEquals(1.5f,blocks.getValue(6).first().quality.density,0f)
            assertEquals(minimum,blocks.getValue(4).first().quality.density,0f)
            assertTrue(blocks.getValue(7).isNotEmpty())
        }
        checkEdges(96,892,12f,1f)
        checkEdges(96,884,24f,1.5f)
    }
}
