package com.inkslate.canvas

import kotlin.test.*

class ExcerptTest {
    @Test fun m3MixedBinaryKeepsLegacyBoundsAndAllElements() {
        val bytes = javaClass.getResourceAsStream("/legacy-m3.bin")!!.use { it.readBytes() }
        val scene = PageCodec.decode(bytes)
        assertEquals("legacy",scene.pageId)
        assertEquals(5,scene.elements.size)
        assertEquals("**旧版**",scene.elements.filterIsInstance<TextElement>().single().markdownText)
        assertEquals(Bounds(.1f,.2f,.8f,.9f),scene.images.single().cropRect)
        assertEquals(Bounds(5f,10f,50f,80f),scene.cards.single().frame)
        assertEquals(scene,PageCodec.decode(PageCodec.encode(scene)))
    }

    @Test fun mixedSelectionCopiesAndPastesDistinctLinksAndResizesWithoutLosingOrigin() {
        val b = Bounds(20f,30f,100f,120f)
        val card = ExcerptCardElement("card",b,-1,0,"link",assetName="cap.png",sourceDocId="pdf",sourcePageIndex=1)
        val pane = DocumentPaneSession("d",PageScene("p",600f,800f,listOf(card,TextElement("t",b,-1,1,"Text"))))
        pane.lasso(b.expand(5f).corners)
        assertEquals(2,pane.selected.size)
        val clip = pane.copySelection()!!
        pane.transform(duplicate=true,delta=Vec2(120f,0f))
        assertTrue(pane.paste(clip,Vec2(400f,400f)))
        assertEquals(3,pane.scene.cards.distinctBy { it.excerptId }.size)
        pane.undo()
        assertEquals(2,pane.scene.cards.size)
        pane.redo()
        pane.selectOnly("card")
        pane.updateElement(card.resized(2,Vec2(200f,230f)))
        pane.reorder(LayerStep.FRONT)
        pane.transform(radians=.3f)
        val moved = pane.selectedBox() as ExcerptCardElement
        assertTrue(moved.width > card.width)
        assertEquals(card.excerptId,moved.excerptId)
        assertEquals(1,moved.sourcePageIndex)
        assertEquals(moved,pane.scene.renderList().last())
    }
}
