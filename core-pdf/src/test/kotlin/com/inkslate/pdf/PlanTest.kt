package com.inkslate.pdf

import com.inkslate.canvas.*
import org.junit.Assert.*
import org.junit.Test

class PlanTest {
    private val originals = List(3) { PlannedPage("p$it", it, 600f, 800f) }
    private fun blank(id: String) = originals.first().copy(pageId = id, sourcePdfPageIndex = null)

    @Test fun mixedOrderRetainsInkAndOutlineTargets() {
        val plan = DocumentPagePlan(originals)
        val inserted = plan.insert(0, blank("front")).insert(2, blank("middle")).insert(5, blank("end"))
        assertEquals(listOf("front", "p0", "middle", "p1", "p2", "end"), inserted.pages.map { it.pageId })
        assertEquals(listOf(1, 3, 4), (0..2).map(inserted::logicalIndex))
        val edited = inserted.move(4, 0).delete(1).delete(3).move(1, 3)
        assertEquals(listOf("p2", "middle", "end", "p0"), edited.pages.map { it.pageId })
        assertEquals(listOf(3, null, 0), (0..2).map(edited::logicalIndex))
        assertEquals(originals, plan.pages)
        assertSame(originals[2], edited.pages[0])
    }

    @Test fun rejectsLastPageDeletionAndAliasedIdsOrSources() {
        val plan = DocumentPagePlan(listOf(blank("first")))
        assertThrows(IllegalArgumentException::class.java) { plan.delete(0) }
        assertThrows(IllegalArgumentException::class.java) { plan.insert(0, blank("first")) }
        assertThrows(IllegalArgumentException::class.java) {
            DocumentPagePlan(originals + originals.first().copy(pageId = "another"))
        }
    }

    @Test fun knownCropCornersAndBothDirectionsForAllRotations() {
        val corners = listOf(Vec2(10f, 420f), Vec2(210f, 420f), Vec2(210f, 20f), Vec2(10f, 20f))
        for (i in 0..3) {
            val box = PdfBox(10f, 20f, 210f, 420f, i*90)
            assertEquals(if (i % 2 == 0) 200f else 400f, box.width, 0f)
            val display = Bounds(0f, 0f, box.width, box.height).corners
            display.forEachIndexed { j, v ->
                assertEquals(corners[(j + 4 - i) % 4], box.pdf(v))
                assertEquals(v, box.canvas(box.pdf(v)))
            }
            val p = Vec2(64.5f, 93.125f)
            assertEquals(p, box.pdf(box.canvas(p)))
            assertEquals(p, box.canvas(box.pdf(p)))
        }
    }

    @Test fun visibleTileEdgesAndBudget() {
        val memory = PdfMemory(256,Long.MAX_VALUE)
        fun region(x: Float, y: Float, budget: Long = memory.available) = memory.layout(listOf(
            PdfViewport(7,600f,800f,ViewportTransform(2f,Vec2(-x,-y)))),400,400,
            PdfQuality.STANDARD,0,0,budget,null).visible
        assertTrue(region(1200f,0f).isEmpty())
        assertEquals(listOf(PdfTileKey(7,1392,1856,512,0,false)),region(450f,0f).drop(1))
        val edge = region(900f,1400f).last()
        assertEquals(368,edge.contentWidth)
        assertEquals(320,edge.contentHeight)
        assertEquals(370,edge.width)
        assertEquals(322,edge.height)
        assertEquals(1,region(0f,0f,1).size)
        val huge = PdfViewport(0,100000f,100000f,ViewportTransform(12f))
        val keys = memory.layout(listOf(huge),1200000,1200000,PdfQuality.ULTRA,0,0,8*MB,null).visible
        assertTrue(keys.size <= 9)
        assertTrue(keys.drop(1).sumOf { it.bytes } <= 8*MB)
    }

    @Test fun substitutePrefersTheMostRecentMatchWithoutChangingEvictionOrder() {
        val lru = ByteLru<Int,String>(9) { it.length.toLong() }
        lru.put(1,"old")
        lru.put(2,"new")
        lru.put(3,"key")
        assertEquals(2 to "new",lru.find { it < 3 })
        assertEquals("old",lru.get(1))
        assertEquals(1 to "old",lru.find { it < 3 })
        assertEquals(2 to "new",lru.find { it == 2 })
        lru.put(4,"add")
        assertNull(lru.get(2))
        assertEquals(9L,lru.used)
    }

    @Test fun accessOrderedByteLimitAndReplacement() {
        val lru = ByteLru<Int, String>(6) { it.length.toLong() }
        lru.put(1, "abc")
        lru.put(2, "xyz")
        assertEquals("abc", lru.get(1))
        lru.put(3, "de")
        assertNull(lru.get(2))
        assertEquals(5L, lru.used)
        lru.put(3, "abcdefgh")
        assertEquals("de", lru.get(3))
        lru.put(3, "longer")
        assertNull(lru.get(1))
        assertEquals(6L, lru.used)
    }

    @Test fun pngDownsamplesBeforeAllocatingOrRejectsHugePlans() {
        val one = pngSize(originals.take(1), 64*MB)
        assertEquals(3072, one.width)
        assertEquals(4096, one.height)
        val strip = pngSize(List(10) { originals.first() }, 32*MB)
        assertTrue(strip.width in 360..2047)
        assertTrue(strip.width.toLong() * strip.height * 4 + 5*MB <= 32*MB)
        assertEquals(strip.height, strip.heights.sum())
        assertThrows(IllegalArgumentException::class.java) { pngSize(List(1000) { originals.first() }, 64*MB) }
        assertThrows(IllegalArgumentException::class.java) { pngSize(originals, 2*MB) }
    }
}
