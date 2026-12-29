package com.inkslate.canvas

import java.util.Base64
import kotlin.test.*

class CompatibilityTest {
    @Test fun readsVerifiedM2InkAndLegacyBoxesWithoutReencoding() {
        val pt = StrokePoint(-10f, 3f, .75f, .2f, -.4f, 410)
        val box = Bounds(2f, 8f, 58f, 38f)
        val page = PageScene("old-page", 595f, 842f, listOf(
            StrokeElement("pen",BrushType.FOUNTAIN_PEN,0xff173542.toInt(),4f,1f,
                listOf(pt,pt.copy(x=20f,timestampMs=420)),1),
            StrokeElement("mark",BrushType.HIGHLIGHTER,-256,15f,.3f,listOf(pt),0),
            ShapeElement("frame",box,-65536,2),
            TextElement("text",box,-1,3,"历史 M2"),
            ImageElement("image",box,0,4,"prior.png",.5f)
        ))
        // Captured from the unmodified e873a49 PageCodec. Preserve the literal including CRC.
        val bytes = Base64.getDecoder().decode(
            "SU5LUwAAAAEAAAMJMNExTL9mcGFnZUlkaG9sZC1wYWdlZXdpZHRo+kQUwABmaGVpZ2h0+kRSgABoZWxlbWVudHOfn2Fzv2Jp" +
            "ZGNwZW5pYnJ1c2hUeXBlbEZPVU5UQUlOX1BFTmljb2xvckFyZ2I6AOjKvWliYXNlV2lkdGj6QIAAAGVhbHBoYfo/gAAAZnBv" +
            "aW50c5+/YXj6wSAAAGF5+kBAAABhcPo/QAAAYXX6PkzMzWF2+r7MzM1hdBkBmv+/YXj6QaAAAGF5+kBAAABhcPo/QAAAYXX6" +
            "PkzMzWF2+r7MzM1hdBkBpP//ZnpJbmRleAH//59hc79iaWRkbWFya2licnVzaFR5cGVrSElHSExJR0hURVJpY29sb3JBcmdi" +
            "OP9pYmFzZVdpZHRo+kFwAABlYWxwaGH6PpmZmmZwb2ludHOfv2F4+sEgAABhefpAQAAAYXD6P0AAAGF1+j5MzM1hdvq+zMzN" +
            "YXQZAZr//2Z6SW5kZXgA//+feCBjb20uaW5rc2xhdGUuY2FudmFzLlNoYXBlRWxlbWVudL9iaWRlZnJhbWVmYm91bmRzv2Fs" +
            "+kAAAABhdPpBAAAAYXL6QmgAAGFi+kIYAAD/aWNvbG9yQXJnYjn//2Z6SW5kZXgCaHJvdGF0aW9u+gAAAABka2luZGlyZWN0" +
            "YW5nbGX//594H2NvbS5pbmtzbGF0ZS5jYW52YXMuVGV4dEVsZW1lbnS/YmlkZHRleHRmYm91bmRzv2Fs+kAAAABhdPpBAAAA" +
            "YXL6QmgAAGFi+kIYAAD/aWNvbG9yQXJnYiBmekluZGV4A2R0ZXh0aeWOhuWPsiBNMmhyb3RhdGlvbvoAAAAA//+feCBjb20u" +
            "aW5rc2xhdGUuY2FudmFzLkltYWdlRWxlbWVudL9iaWRlaW1hZ2VmYm91bmRzv2Fs+kAAAABhdPpBAAAAYXL6QmgAAGFi+kIY" +
            "AAD/aWNvbG9yQXJnYgBmekluZGV4BGdhc3NldElkaXByaW9yLnBuZ2hyb3RhdGlvbvo/AAAA////bXNjaGVtYVZlcnNpb24B" +
            "/w=="
        )
        assertEquals(page,PageCodec.decode(bytes))
        bytes[bytes.lastIndex] = 1
        assertFails { PageCodec.decode(bytes) }
    }
}
