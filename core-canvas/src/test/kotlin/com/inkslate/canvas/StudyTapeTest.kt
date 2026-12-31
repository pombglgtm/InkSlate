package com.inkslate.canvas

import kotlin.test.*

class StudyTapeTest {
    private val strip = TapeElement("t",Bounds(80f,60f,270f,92f),0xff76b4ec.toInt(),4)

    @Test fun tapesCoexistWithLegacyInkAndRoundTripBothStylesWithoutChangingThePageVersion() {
        val old = PageCodec.decode(legacy())
        val revealed = strip.copy(id="r",style=TapeStyle.STRIPED,rotation=.37f,revealed=true,zIndex=5)
        val mixed = old.copy(elements=old.elements+strip+revealed)
        val bytes = PageCodec.encode(mixed)
        val restored = PageCodec.decode(bytes)
        assertEquals(mixed,restored)
        assertEquals(1,restored.schemaVersion)
        assertEquals(TapeStyle.SOLID,strip.style)
        assertFalse(strip.revealed)
        assertEquals(listOf(strip,revealed),restored.tapes)
        assertEquals(old.renderList()+strip+revealed,restored.renderList())
        assertContentEquals(bytes,PageCodec.encode(restored))
        assertContentEquals(legacy(),PageCodec.encode(restored.copy(elements=restored.elements.dropLast(2))))
        assertFailsWith<IllegalArgumentException> { strip.copy(frame=Bounds(0f,0f,10f,0f)) }
        assertFailsWith<IllegalArgumentException> { strip.copy(rotation=Float.NaN) }
        assertFailsWith<IllegalArgumentException> { strip.copy(colorArgb=0x00662211) }
        assertFailsWith<IllegalArgumentException> { PageCodec.decode(bytes.apply { this[lastIndex]=0 }) }
    }

    @Test fun rotatedHitLassoMoveScaleTurnColorLayerAndPasteAreAtomicAndIndexed() {
        val first = strip.copy(rotation=.4f)
        val under = TextElement("answer",Bounds(10f,10f,24f,24f),-1,0,"answer")
        val page = PageScene("p",500f,300f,listOf(under,first))
        val pane = DocumentPaneSession("doc",page)
        pane.tools = PenBox(tool=Tool.LASSO)
        assertTrue(first.hit(first.toWorld(Vec2(90f,75f))))
        assertFalse(first.hit(first.bounds.corners.first()))
        pane.lasso(first.bounds.expand(3f).corners)
        assertEquals(setOf(strip.id),pane.selected)
        pane.transform(delta=Vec2(280f,130f),scale=.8f,color=0x00304216)
        val moved = pane.selectedBox() as TapeElement
        assertEquals(first.frame.center+Vec2(280f,130f),moved.frame.center)
        assertEquals(first.width*.8f,moved.width,.001f)
        assertEquals(0xff304216.toInt(),moved.colorArgb)
        assertTrue(pane.visible(first.bounds).isEmpty())
        assertEquals(listOf(moved),pane.visible(moved.bounds))
        pane.rotateSelectionTo(snapDegrees(87f))
        val rotated = pane.selectedBox() as TapeElement
        assertEquals(90f,rotated.rotationDeg,.001f)
        val resized = rotated.resized(2,rotated.handles()[2]+Vec2(-10f,12f)) as TapeElement
        assertTrue(resized.width>rotated.width && resized.height>rotated.height)
        pane.updateElement(resized)
        pane.reorder(LayerStep.BACK)
        assertEquals("t",pane.scene.renderList().first().id)
        pane.reorder(LayerStep.FRONT)
        assertEquals("t",pane.scene.renderList().last().id)
        val clip = assertNotNull(pane.copySelection())
        val next = DocumentPaneSession("doc",page.copy(pageId="p2",elements=emptyList()))
        assertTrue(next.paste(clip,Vec2(165f,120f)))
        val copy = next.selectedBox() as TapeElement
        assertNotEquals(strip.id,copy.id)
        assertEquals(90f,copy.rotationDeg,.001f)
        assertEquals(moved.colorArgb,copy.colorArgb)
        assertEquals(Vec2(165f,120f),copy.frame.center)
        next.deleteSelection()
        assertTrue(next.scene.elements.isEmpty())
        next.undo()
        assertEquals(copy,next.element(copy.id))
        next.undo()
        assertTrue(next.scene.elements.isEmpty())
        next.redo()
        assertEquals(listOf(copy),next.visible(copy.bounds))
        while (pane.history.canUndo) pane.undo()
        assertEquals(page,pane.scene)
    }

    @Test fun tinyMasksCannotCollapseATransformOrMakeAnEntireBoardDisappear() {
        // A valid small tape is thinner than a float step at the opposite edge of the board.
        val tiny = strip.copy(frame=Bounds(1f,1f,1.25f,1.25f))
        val dot = StrokeElement("dot",BrushType.BALLPOINT,-1,1.5f,1f,listOf(StrokePoint(
            -9_900_000f,-9_900_000f,.4f,0f,0f,0L)),0)
        val board = PageScene("board",100f,100f,listOf(dot,tiny))
        val pane = DocumentPaneSession("d",board)
        pane.selectOnly(tiny.id)
        pane.transform(delta=Vec2(9_000_000f,0f))
        assertSame(board,pane.scene)
        assertFalse(pane.history.canUndo)
        assertFalse(pane.paste(assertNotNull(pane.copySelection()),Vec2(9_000_000f,0f)))
        assertSame(tiny,pane.element(tiny.id))
        val fitted = assertNotNull(InfiniteCanvas.export(board))
        assertEquals(2,fitted.elements.size)
        assertEquals(tiny.id,fitted.tapes.single().id)
        assertTrue(fitted.tapes.single().width>0f && fitted.tapes.single().height>0f)
        assertTrue(fitted.tapes.single().width < .01f && fitted.tapes.single().height < .01f)
        assertEquals(board,PageCodec.decode(PageCodec.encode(board)))
    }

    @Test fun pageCommandsToggleOnlyMasksAndNeitherHighlightEraserNorScribbleCanRemoveThem() {
        val other = strip.copy(id="two",revealed=true)
        val data = PageCodec.decode(legacy())
        val before = data.copy(elements=data.elements+strip+other)
        val pane = DocumentPaneSession("d",before)
        pane.toggleAllTapes()
        assertTrue(pane.scene.tapes.all { it.revealed })
        pane.toggleAllTapes()
        assertTrue(pane.scene.tapes.none { it.revealed })
        assertEquals(data.elements,pane.scene.elements.dropLast(2))
        pane.undo()
        assertTrue(pane.scene.tapes.all { it.revealed })
        pane.undo()
        assertEquals(before,pane.scene)
        assertFalse(pane.history.canUndo)
        for (mode in EraseMode.entries) pane.erase(listOf(strip.frame.center),20f,mode,true)
        pane.eraseScribble(List(5) { i -> StrokePoint(if (i%2==0) 90f else 224f,72f,.5f,0f,0f,i*50L) },1f,5f)
        assertEquals(listOf(strip,other),pane.scene.tapes)
        val empty = DocumentPaneSession("d",data)
        empty.toggleAllTapes()
        assertFalse(empty.history.canUndo)
    }

    // Synthetic ColorExportTest page from the approved v1.0.0 build, eee0c2e.
    private fun legacy() = requireNotNull(javaClass.getResourceAsStream("/legacy-v1.0.0.bin")).use { it.readBytes() }

    @Test fun versionOneArchiveStillDecodesAndReencodesByteForByte() {
        val bytes = legacy()
        val page = PageCodec.decode(bytes)
        assertEquals(1,page.schemaVersion)
        assertEquals("page",page.pageId)
        assertEquals(384f,page.width)
        assertEquals(144f,page.height)
        val strokes = page.elements.map { it as StrokeElement }
        assertEquals(listOf(BrushType.FOUNTAIN_PEN,BrushType.BALLPOINT,BrushType.HIGHLIGHTER),
            strokes.map { it.brushType })
        assertEquals(listOf(0xff082b58.toInt(),0xff007bd2.toInt(),0xff93d733.toInt()),strokes.map { it.colorArgb })
        assertEquals(.38f,strokes.last().alpha)
        assertContentEquals(bytes,PageCodec.encode(page))
    }
}
