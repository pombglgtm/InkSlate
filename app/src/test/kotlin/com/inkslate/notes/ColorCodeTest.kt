package com.inkslate.notes

import org.junit.Assert.*
import org.junit.Test

class ColorCodeTest {
    @Test fun hsvRoundTripsOpaqueColorsIncludingGreysWrapAndBoundaries() {
        for (r in 0..255 step 5) for (g in 0..255 step 5) for (b in 0..255 step 5) {
            val rgb = 0xff000000.toInt() or (r shl 16) or (g shl 8) or b
            assertEquals(rgb,hsvToRgb(rgbToHsv(rgb)))
        }
        assertEquals("#FF0000",rgbHex(hsvToRgb(Hsv(360f,1f,1f))))
        assertEquals("#0000FF",rgbHex(hsvToRgb(Hsv(-120f,1f,1f))))
        assertEquals("#000000",rgbHex(hsvToRgb(Hsv(87f,1f,-1f))))
        assertEquals("#FFFFFF",rgbHex(hsvToRgb(Hsv(80f,-1f,2f))))
        assertEquals("#008080",rgbHex(hsvToRgb(Hsv(180f,1f,.5f))))
    }

    @Test fun onlyHashAndSixAsciiHexDigitsProduceOpaqueSrgb() {
        assertEquals(0xff000000.toInt(), parseRgb("#000000"))
        assertEquals(-1, parseRgb("#ffffff"))
        assertEquals(0xff09aB4c.toInt(), parseRgb("#09aB4c"))
        assertEquals("#09AB4C", rgbHex(0xff09ab4c.toInt()))
        for (bad in listOf("", "abc", "#abc", "#12345", "123456", "#1234567", "#FF0088EE",
            " #123456", "#123456 ", "#123456\n", "#+00011", "#-FFFFF", "#00GG22", "#ＡＢ３４Ｆ０",
            "＃000000", "#12 456", "#12\u0000345", "#0011😀")) assertNull(bad, parseRgb(bad))
    }

    @Test fun sliderChannelsChangeOnlyTheirOwnByteAndRoundTripExactly() {
        val start = 0xff123456.toInt()
        assertEquals("#003456", rgbHex(RgbChannel.RED.replace(start, 0)))
        assertEquals("#12FF56", rgbHex(RgbChannel.GREEN.replace(start, 255)))
        assertEquals("#1234A5", rgbHex(RgbChannel.BLUE.replace(start, 165)))
        for (channel in RgbChannel.entries) for (n in 0..255) {
            val changed = channel.replace(start, n)
            assertEquals(n, channel.value(changed))
            assertEquals(changed, parseRgb(rgbHex(changed)))
        }
    }

    @Test fun presetsKeepLegacyInksAndAreUniqueAndOpaque() {
        val colors = builtInInks.map { it.color }
        assertEquals(20, colors.size)
        assertEquals(20, colors.toSet().size)
        assertTrue(colors.all { it ushr 24 == 255 })
        assertTrue(colors.containsAll(listOf(0xff18243a, 0xff225dd4, 0xff14786c, 0xffc63d48,
            0xff8043a4, 0xffffbf25, 0xff83db75, 0xffed70b0).map(Long::toInt)))
    }
}
