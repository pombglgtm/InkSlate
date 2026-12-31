package com.inkslate.pdf

import com.inkslate.canvas.ViewportTransform
import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

class PdfMemoryTest {
    @Test fun retainExactDetailAllocationAndBlockSizeUnderRuntimeAndSplitHeapCaps() {
        var profiles = 0
        for (mb in 0..540) for (ram in listOf(Long.MAX_VALUE,mb * MB - 12345,127 * MB + 21)) {
            val memory = PdfMemory(mb,ram)
            val limit = min(256 * MB,min(mb * MB,ram).coerceAtLeast(0)/2)
            val oldReserve = limit / 16
            val oldWorking = (limit - oldReserve) / 2 - min(4 * MB,limit/32)
            val oldDetail = min(80 * MB,oldWorking - oldWorking/5)
            assertEquals(limit,memory.limit)
            assertTrue(memory.detail >= oldDetail)
            val live = memory.thumbnails + memory.previews + memory.detail
            assertTrue(live + memory.inFlight <= limit)
            assertTrue(2*live + memory.inFlight <= 2*limit)
            assertTrue(memory.previews >= 0)
            assertTrue(memory.inFlight <= oldReserve)
            assertEquals(min(oldReserve, max(4L*516*516,memory.previews/memory.previewSlots)),memory.inFlight)
            if (limit>=32*MB) assertTrue(memory.inFlight >= 4L*516*516)
            profiles++
        }
        println("BUDGET profiles=$profiles qualityLevels=${PdfQuality.entries.size}")
    }

    @Test fun anyAspectFitsItsSlotAsPressureRisesAndVisibleAndPrefetchedKeysMatch() {
        for (heap in listOf(16,64,96,128,192,256,384,512)) {
            val memory = PdfMemory(heap,Long.MAX_VALUE)
            val slots = when {
                heap>=512 -> 10
                heap>=384 -> 8
                heap>=192 -> 7
                else -> 5
            }
            assertEquals(slots,memory.previewSlots)
            for ((w,h) in listOf(595f to 842f,842f to 595f,100000f to 1f,
                    1f to 100000f,595.3f to 842.75f,700f to 700f,12f to 15f)) {
                val view = PdfViewport(1,w,h,ViewportTransform(2f))
                var previous = Long.MAX_VALUE
                for (pressure in 0..2) {
                    val key = requireNotNull(memory.preview(1,w,h,pressure))
                    assertTrue(key.bytes <= memory.inFlight)
                    assertTrue(key.bytes * slots <= memory.previews)
                    assertTrue("$heap $w x $h pressure=$pressure",key.bytes < previous)
                    previous = key.bytes
                    val visible = memory.plan(listOf(view),640,480,PdfQuality.ULTRA,pressure=pressure)
                    assertEquals(key,visible.single { it.preview })
                    if (pressure==1) assertEquals(
                        memory.plan(listOf(view),640,480,PdfQuality.STANDARD).drop(1),visible.drop(1))
                    if (pressure==2) assertEquals(listOf(key),visible)
                }
            }
        }
        assertNull(PdfMemory(0,0).preview(0,100f,100f,0))
    }
}
