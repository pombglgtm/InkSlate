package com.inkslate.pdf

import com.inkslate.canvas.Bounds
import org.junit.Assert.*
import org.junit.Test

class TileSafetyTest {
    @Test fun twelveTimesAtLastCornerCapsMatrixTranslationAndCoversFinalPixel() {
        val keys = tiles(12, 100000f, 99999f, Bounds(99800f, 99880f, 100100f, 100100f), 12f, 900, 12)
        assertTrue(keys.first().preview)
        assertTrue(keys.size in 2..13)
        val last = keys.last()
        assertTrue("unbounded PDFium coordinate ${last.fullWidth}", last.fullWidth <= 32768)
        assertTrue(last.fullHeight <= 32768)
        assertEquals(last.fullWidth, last.x + last.width)
        assertEquals(last.fullHeight, last.y + last.height)
        assertTrue(keys.drop(1).all { it.width in 1..512 && it.height in 1..512 })
    }

    @Test fun invalidRegionsAndOversizedPreviewsAreRejectedBeforeAllocation() {
        for (key in listOf<() -> PdfTileKey>(
            { PdfTileKey(-1, 500, 500, 0, 0, true) },
            { PdfTileKey(0, 0, 500, 0, 0, false) },
            { PdfTileKey(0, Int.MAX_VALUE, 10, Int.MIN_VALUE, 0, false) },
            { PdfTileKey(0, 500, 500, 500, 0, false) },
            { PdfTileKey(0, 500, 500, 0, -1, false) },
            { PdfTileKey(0, 2049, 2049, 0, 0, true) },
            { PdfTileKey(0, 320, 320, 10, 0, true) }
        )) assertThrows(IllegalArgumentException::class.java) { key() }
    }
}
