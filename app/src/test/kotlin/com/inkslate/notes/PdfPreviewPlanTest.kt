package com.inkslate.notes

import com.inkslate.canvas.*
import com.inkslate.pdf.*
import org.junit.Assert.*
import org.junit.Test

class PdfPreviewPlanTest {
    // v1.0.0 measurements for readings(), primary first. Each digit is 2× the
    // minimum density for that sheet (0 means it had no sharp crop).
    private val legacy = """
        192 STANDARD 2,2,22,222,2,2,22,2,2,2,22,2,2,2,22,2,2,2,22,2,222,222,2,2,22,222,2,2,22,222,2,2,22,2,2,2,22,2,2,2,22,2,222,222
        192 HIGH 3,2,32,333,3,2,32,3,2,2,32,3,2,2,32,2,2,2,32,2,333,332,3,2,30,333,2,2,30,333,2,2,30,2,2,2,30,2,2,2,30,2,333,233
        192 ULTRA 4,2,32,444,3,2,32,4,2,2,32,3,2,2,32,2,2,2,32,2,444,340,4,2,30,444,2,2,30,444,2,2,30,2,2,2,30,2,2,2,30,2,444,244
        256 STANDARD 2,2,22,222,2,2,22,2,2,2,22,2,2,2,22,2,2,2,22,2,222,222,2,2,22,222,2,2,22,222,2,2,22,2,2,2,22,2,2,2,22,2,222,222
        256 HIGH 3,3,33,333,3,3,33,3,3,3,33,3,3,3,33,3,3,3,33,3,333,333,3,3,33,333,3,3,33,333,3,3,33,3,3,3,33,3,3,3,33,3,333,333
        256 ULTRA 4,3,40,444,3,3,40,4,3,3,40,3,3,3,40,3,3,3,40,3,444,344,4,3,33,444,3,3,33,444,3,3,33,3,3,3,33,3,3,3,33,3,444,343
        384 STANDARD 2,2,22,222,2,2,22,2,2,2,22,2,2,2,22,2,2,2,22,2,222,222,2,2,22,222,2,2,22,222,2,2,22,2,2,2,22,2,2,2,22,2,222,222
        384 HIGH 3,3,33,333,3,3,33,3,3,3,33,3,3,3,33,3,3,3,33,3,333,333,3,3,33,333,3,3,33,333,3,3,33,3,3,3,33,3,3,3,33,3,333,333
        384 ULTRA 4,4,44,444,4,4,44,4,4,4,44,4,4,4,44,4,4,4,44,4,444,444,4,3,43,444,3,3,43,444,3,3,43,4,3,3,43,3,3,3,43,3,444,420
        512 STANDARD 2,2,22,222,2,2,22,2,2,2,22,2,2,2,22,2,2,2,22,2,222,222,2,2,22,222,2,2,22,222,2,2,22,2,2,2,22,2,2,2,22,2,222,222
        512 HIGH 3,3,33,333,3,3,33,3,3,3,33,3,3,3,33,3,3,3,33,3,333,333,3,3,33,333,3,3,33,333,3,3,33,3,3,3,33,3,3,3,33,3,333,333
        512 ULTRA 4,4,44,444,4,4,44,4,4,4,44,4,4,4,44,4,4,4,44,4,444,444,4,4,44,444,4,4,44,444,4,4,44,4,4,4,44,4,4,4,44,4,444,444
    """.trimIndent().lines().associate { it.substringBeforeLast(' ') to it.substringAfterLast(' ').split(',') }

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
            val rows = cases.mapIndexed { n,reading ->
                val views = reading.pages.sortedBy { kotlin.math.abs(it.index-2) }
                    .map { PdfViewport(it.index,it.paper.x,it.paper.y,it.tr) }
                val keys = memory.plan(views,reading.window.x.toInt(),reading.window.y.toInt(),quality)
                assertTrue(keys.filterNot { it.preview }.sumOf { it.bytes } <= memory.detail)
                assertTrue(keys.filter { it.preview }.sumOf { it.bytes } <= memory.previews)
                assertTrue(keys.all { it.bytes <= memory.inFlight })
                val minima = legacy.getValue("$heap $quality")[n]
                assertEquals(views.size,minima.length)
                views.mapIndexed { j,view ->
                    val blocks = keys.filter { !it.preview && it.page == view.page }
                    val ratio = blocks.minOfOrNull { it.sampling(view) } ?: 0.0
                    val floor = minima[j].digitToInt()*.5
                    assertTrue("$heap ${reading.id} $quality page=${view.page}: $ratio < $floor",ratio>=floor)
                    assertTrue(blocks.all { it.sampling(view)==ratio })
                    if (heap==512) assertTrue(ratio>=quality.density)
                    (2*ratio).toInt().toString()
                }.joinToString("")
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
            val patches = keys.filterNot { it.preview }
            val density = patches.minOf { it.sampling(view) }.toFloat()
            observed += density
            assertTrue(patches.all { it.sampling(view)>=quality.density })
            println("SPLIT heap=$heap surface=${w}x$h request=$quality detail=${memory.detail} " +
                "allocated=${patches.sumOf { it.bytes }} density=$density")
        }
        checkPane(96,1509,1400,4.9109244f,-706.875f,140.375f,PdfQuality.HIGH)
        checkPane(128,1003,1592,3.210084f,-453.87506f,159.57501f,PdfQuality.ULTRA)
        assertTrue(observed[0]>=1.5f && observed[1]>=2f)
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
            val blocks = keys.filterNot { it.preview }.groupBy { it.page }
            assertTrue(keys.filterNot { it.preview }.sumOf { it.bytes } <= memory.detail*2/3)
            assertEquals(1,keys.filter { it.preview }.map { it.width to it.height }.distinct().size)
            assertTrue(blocks.getValue(6).all { it.sampling(views[0])>=1.5 })
            assertTrue(blocks.getValue(4).all { it.sampling(views[3])>=minimum })
            assertTrue(blocks.getValue(7).isNotEmpty())
        }
        checkEdges(96,892,12f,1f)
        checkEdges(96,884,24f,1.5f)
    }
}
