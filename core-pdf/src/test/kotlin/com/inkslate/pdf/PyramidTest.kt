package com.inkslate.pdf

import com.inkslate.canvas.Vec2
import com.inkslate.canvas.ViewportTransform
import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

class PyramidTest {
    @Test fun halfOctaveIsPageLocalAndOnlyChangesAtLevelCrossings() {
        val memory = PdfMemory(512,Long.MAX_VALUE)
        for (quality in PdfQuality.entries) {
            val levels = mutableListOf<Double>()
            for (i in 0..470) {
                val scale = .5f+i*.024f
                val tr = ViewportTransform(scale,Vec2(-82.75f,-103.375f))
                val page = PdfViewport(2,595.63f,842.875f,tr)
                val keys = memory.plan(listOf(page),780,560,quality,91).drop(1)
                val first = keys.first()
                val sx = first.fullWidth/page.width.toDouble()
                val sy = first.fullHeight/page.height.toDouble()
                val aim = scale.toDouble()*quality.density
                assertTrue(sx >= aim && sx <= aim*sqrt(2.0)+1/page.width)
                assertTrue(sy >= aim && sy <= aim*sqrt(2.0)+1/page.height)
                if (levels.lastOrNull()!=sx) levels += sx
                val other = page.copy(transform=tr.pan(Vec2(-1f,0f)))
                val shifted = memory.plan(listOf(other),780,560,quality,91).drop(1)
                assertTrue(shifted.any { it in keys })
                assertTrue(shifted.all { it.fullWidth==first.fullWidth && it.generation==91L })
            }
            assertTrue(levels.size>=9)
            levels.zipWithNext().forEach { (small,large) -> assertEquals(small*sqrt(2.0),large,.003) }
        }
    }

    @Test fun physicalByteCountIncludesEveryInteriorApronAndOnePixelTerminalStrips() {
        var checks = 0
        for (w in listOf(1,511,512,513,514,1024,1025,1026,2245,32764)) {
            for (h in listOf(1,512,513,1024,1025,3071)) {
                for (x in 0..(w-1)/512) for (y in 0..(h-1)/512) {
                    val grid = TileGrid(3,7,0,w,h,x..min(x+2,(w-1)/512),y..min(y+1,(h-1)/512))
                    val keys = grid.visible()
                    assertEquals("w=$w h=$h x=$x y=$y",keys.sumOf { it.bytes },grid.bytes)
                    for (key in keys) {
                        assertEquals(if (key.x==0) 0 else 2,key.padLeft)
                        assertEquals(if (key.y==0) 0 else 2,key.padTop)
                        assertEquals(min(w,key.x+514),key.x-key.padLeft+key.width)
                        assertEquals(min(h,key.y+514),key.y-key.padTop+key.height)
                        assertTrue(key.width<=516 && key.height<=516)
                    }
                    checks++
                }
            }
        }
        println("APRON verified grids=$checks")
    }

    @Test fun overscanIsOneRingFollowsTheLeadingEdgeAndPaysForVisiblePixelsFirst() {
        for (heap in listOf(96,128,192,256,384,512)) for (share in 1..3) {
            val memory = PdfMemory(heap,Long.MAX_VALUE)
            val viewport = PdfViewport(3,595f,842f,ViewportTransform(8f,Vec2(-1460f,-2421f)))
            for (dir in listOf(Vec2(0f,1f),Vec2(0f,-1f),Vec2(-1f,0f),Vec2(1f,0f))) {
                val budget = memory.available*share/3
                val layout = memory.layout(listOf(viewport),800,540,PdfQuality.HIGH,47,0,budget,dir)
                val visible = layout.visible.filterNot { it.preview }
                val ring = layout.overscan
                assertTrue(visible.isNotEmpty())
                assertTrue((visible+ring).sumOf { it.bytes }<=budget)
                val centers = visible.map { (it.destination(viewport).center-Vec2(400f,270f)).length() }
                assertEquals(centers.sorted(),centers)
                if (heap>=192 && share==3) {
                    assertTrue(ring.isNotEmpty())
                    val dx = visible.map { it.x }.distinct().size
                    val dy = visible.map { it.y }.distinct().size
                    assertEquals(2*dx+2*dy+4,ring.size)
                    val front = ring.first()
                    assertTrue((front.destination(viewport).center-Vec2(400f,270f)).dot(dir)>0)
                }
                for (key in ring) {
                    assertFalse(key in visible)
                    assertEquals(47L,key.generation)
                    assertTrue(visible.any { it.fullWidth==key.fullWidth &&
                        abs(it.x-key.x)<=512 && abs(it.y-key.y)<=512 })
                }
            }
        }
    }

    @Test fun pinnedVisibleTilesSurviveEvictionEvenWhenAnObsoleteDrawReadAnOlderKey() {
        val lru = ByteLru<Int,String>(6) { it.length.toLong() }
        lru.put(0,"aa")
        lru.put(1,"bb")
        lru.put(2,"cc")
        val pinned = setOf(0,1)
        assertTrue(lru.put(3,"dd",pinned))
        assertNull(lru.get(2))
        assertFalse(lru.put(4,"eee",pinned))
        assertEquals("aa",lru.get(0))
        assertEquals("bb",lru.get(1))
        assertTrue(lru.used<=6)
    }

    @Test fun transitionPriorityUsesOwnedRegionsButCanNeverBlockAPinnedTarget() {
        val old = PdfTileKey(3,1024,1024,0,0,false,9)
        val live = PdfTileKey(3,2048,2048,512,512,false,9)
        assertTrue(old.overlaps(live) && live.overlaps(old))
        assertFalse(old.overlaps(live.copy(x=1024))) // only the aprons overlap
        assertFalse(old.overlaps(live.copy(y=1024)))
        assertFalse(old.overlaps(live.copy(page=4)))
        assertFalse(old.overlaps(live.copy(generation=10)))
        val last = PdfTileKey(3,32764,32764,32256,32256,false,9)
        assertTrue(last.overlaps(live.copy(x=1536,y=1536)))

        val cache = ByteLru<PdfTileKey,String>(6) { it.length.toLong() }
        val away = old.copy(x=512)
        val target = live.copy(x=0)
        assertTrue(cache.put(old,"L1"))
        assertTrue(cache.put(away,"--"))
        assertTrue(cache.put(target,"T1"))
        assertTrue(cache.put(live,"T2",setOf(target)) { it.overlaps(live) })
        assertTrue(old in cache && away !in cache)
        val final = live.copy(y=0)
        assertTrue(cache.put(final,"T3",setOf(target,live)) { true })
        assertTrue(target in cache && live in cache && final in cache && old !in cache)
        assertEquals(6L,cache.used)
    }
}
