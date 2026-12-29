package com.inkslate.notes

import org.junit.Assert.*
import org.junit.Test

class ColorCodeTest {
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
