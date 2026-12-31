package com.inkslate.pdf

import com.inkslate.canvas.Vec2
import com.inkslate.canvas.ViewportTransform
import org.junit.Assert.*
import org.junit.Test

class TileSafetyTest {
    @Test fun twelveTimesAtLastCornerCapsMatrixTranslationAndCoversFinalPixel() {
        val page = PdfViewport(12,100000f,99999f,ViewportTransform(12f,Vec2(-99800f,-99880f)*12f))
        val keys = PdfMemory(256,Long.MAX_VALUE).plan(listOf(page),3600,2640,PdfQuality.ULTRA)
        assertTrue(keys.first().preview)
        assertTrue(keys.size in 2..13)
        val last = keys.last()
        assertTrue("unbounded PDFium coordinate ${last.fullWidth}", last.fullWidth <= 32764)
        assertTrue(last.fullHeight <= 32764)
        assertEquals(last.fullWidth, last.x + last.width - last.padLeft)
        assertEquals(last.fullHeight, last.y + last.height - last.padTop)
        assertTrue(keys.drop(1).all { it.contentWidth in 1..512 && it.contentHeight in 1..512 &&
            it.width <= 516 && it.height <= 516 })
    }

    @Test fun invalidRegionsAndOversizedPreviewsAreRejectedBeforeAllocation() {
        for (key in listOf<() -> PdfTileKey>(
            { PdfTileKey(-1, 500, 500, 0, 0, true) },
            { PdfTileKey(0, 0, 500, 0, 0, false) },
            { PdfTileKey(0, Int.MAX_VALUE, 10, Int.MIN_VALUE, 0, false) },
            { PdfTileKey(0, 500, 500, 500, 0, false) },
            { PdfTileKey(0, 500, 500, 0, -1, false) },
            { PdfTileKey(0, 2049, 2049, 0, 0, true) },
            { PdfTileKey(0, 320, 320, 10, 0, true) },
            { PdfTileKey(1, 32765, 300, 0, 0, false) },
            { PdfTileKey(1, 2048, 2048, 511, 0, false) }
        )) assertThrows(IllegalArgumentException::class.java) { key() }
    }
}
