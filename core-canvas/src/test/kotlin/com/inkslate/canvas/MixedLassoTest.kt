package com.inkslate.canvas

import kotlin.math.*
import kotlin.test.*

class MixedLassoTest {
    private val stroke = StrokeElement("s",BrushType.DASHED,23,2f,.8f,
        listOf(StrokePoint(4f,4f,1f,0f,0f,2),StrokePoint(8f,8f,1f,0f,0f,3)),1)
    private val outline = ShapeGeometry(ShapeKind.TRIANGLE,listOf(Vec2(10f,2f),Vec2(24f,14f),Vec2(10f,14f)))
    private val shape = outline.element("triangle",Preset(BrushType.DASHED,0xff1155cc.toInt(),3f),.65f,3)
    private val text = TextElement("title",Bounds(10f,21f,90f,60f),123,2,"# 中文",fontSize=13f)
    private val photo = ImageElement("photo",Bounds(20f,80f,70f,120f),42,0,"fixture.png",
        cropRect=Bounds(.2f,.1f,.9f,.6f))
    private val page = PageScene("p1",600f,800f,listOf(stroke,shape,text,photo))
    private val area = Bounds(-5f,-5f,130f,130f)
    private val pane = DocumentPaneSession("doc",page)

    @Test fun cborAndRotatedMasksKeepTheOriginalRectangleAndExcludeInvisiblePixels() {
        val rotated = photo.copy(rotation=(PI/2).toFloat())
        assertEquals(Bounds(41f,85f,61f,120f),rotated.bounds)
        assertTrue(rotated.hit(Vec2(55f,100f)))
        assertFalse(rotated.hit(Vec2(30f,100f)))
        val mask = photo.copy(id="mask",cropRect=null,cropPolygon=listOf(Vec2(0f,0f),Vec2(1f,0f),Vec2(0f,1f)))
        assertFalse(mask.hit(Vec2(64f,114f)))
        assertTrue(mask.hit(Vec2(29f,85f)))
        val scene = page.copy(elements=page.elements+mask)
        assertEquals(scene,PageCodec.decode(PageCodec.encode(scene)))
        assertFails { mask.copy(cropPolygon=listOf(Vec2(-1f,0f))) }
    }

    @Test fun oneSelectionMovesAllFourTypesAndPreservesImageColorMaskAndUndo() {
        pane.lasso(area.corners)
        assertEquals(4,pane.selected.size)
        val delta = Vec2(-49_900f,49_900f)
        pane.transform(delta,2f,(PI/2).toFloat(),0xffabcd12.toInt())
        val moved = pane.scene
        assertTrue(pane.visible(area).isEmpty())
        val destination = area.move(delta).expand(180f)
        val all = pane.visible(destination)
        assertEquals(listOf("photo","s","title","triangle"),all.map { it.id })
        val image = all[0] as ImageElement
        assertEquals(42,image.colorArgb)
        assertEquals(photo.cropRect,image.cropRect)
        assertEquals(100f,image.width)
        assertEquals(90f,image.rotationDeg,.001f)
        assertEquals(4f,(all[1] as StrokeElement).baseWidth)
        assertEquals(26f,(all[2] as TextElement).fontSize)
        assertEquals(6f,(all[3] as ShapeElement).lineWidth)
        assertTrue(all.drop(1).all { (if (it is StrokeElement) it.colorArgb else (it as BoxElement).colorArgb) == 0xffabcd12.toInt() })
        pane.undo()
        assertEquals(page,pane.scene)
        assertTrue(pane.visible(destination).isEmpty())
        pane.redo()
        assertEquals(moved,pane.scene)
        assertEquals(all,pane.visible(destination))
    }

    @Test fun layerMovesRespectRelativeOrderAndAreReversibleAsOneCommand() {
        pane.selectOnly("s")
        fun order() = pane.visible(area).map { it.id }
        val old = order()
        for ((move,slot) in listOf(LayerStep.FRONT to 3,LayerStep.BACK to 0,LayerStep.UP to 2,LayerStep.DOWN to 0)) {
            pane.selectOnly("s")
            pane.reorder(move)
            assertEquals(slot,order().indexOf("s"))
            val reordered = pane.scene
            pane.undo()
            assertEquals(old,order())
            pane.redo()
            assertEquals(reordered,pane.scene)
            pane.undo()
        }
    }

    @Test fun clipboardIsDocumentScopedAndCrossPagePasteIsOneUndoableEdit() {
        pane.lasso(area.corners)
        val clip = assertNotNull(pane.copySelection())
        val other = DocumentPaneSession("other",PageScene("else",600f,800f))
        assertFalse(other.paste(clip,area.center))
        assertFalse(other.history.canUndo)
        val target = DocumentPaneSession("doc",PageScene("p2",600f,800f))
        val point = Vec2(280f,380f)
        assertTrue(target.paste(clip,point))
        assertEquals(4,target.selected.size)
        assertTrue((point-assertNotNull(target.selectionBounds()).center).length() < .01f)
        assertTrue(pane.selected.intersect(target.selected).isEmpty())
        val saved = target.scene
        assertEquals(photo.assetName,saved.elements.filterIsInstance<ImageElement>().single().assetName)
        target.undo()
        assertNull(target.selectionBounds())
        assertTrue(target.visible(Bounds.of(listOf(point)).expand(150f)).isEmpty())
        target.redo()
        assertEquals(saved,target.scene)
    }

    @Test fun rotatedTextNeverInflatesAndACroppedAwayCornerCannotBeLassoed() {
        val image = photo.copy(cropRect=null,cropPolygon=listOf(Vec2(0f,0f),Vec2(1f,0f),Vec2(0f,1f)))
        pane.updateElement(image)
        pane.lasso(Bounds(60f,110f,70f,120f).corners)
        assertTrue(pane.selected.isEmpty())
        pane.selectOnly(text.id)
        repeat(8) { pane.transform(radians=(PI/4).toFloat()) }
        val changed = pane.scene.elements.filterIsInstance<TextElement>().single()
        assertEquals(text.width,changed.width,.001f)
        assertEquals(text.height,changed.height,.001f)
        assertTrue((text.frame.center-changed.frame.center).length() < .001f)
    }

    @Test fun editingShapeHandlesRebuildsTheIndexAndPreservesThePen() {
        pane.selectOnly("triangle")
        val revised = shape.withHandle(1,Vec2(460f,250f))
        val near = Bounds(459f,249f,461f,251f)
        assertTrue(pane.visible(near).isEmpty())
        pane.updateElement(revised)
        assertEquals(listOf(revised),pane.visible(near))
        assertEquals(BrushType.DASHED,revised.brushType)
        assertEquals(.65f,revised.alpha)
        pane.undo()
        assertTrue(pane.visible(near).isEmpty())
        pane.redo()
        assertEquals(listOf(revised),pane.visible(near))
    }

    @Test fun erasingARecognizedShapeTargetsTheOutlineAndIsOneReversibleCommand() {
        val rect = ShapeGeometry(ShapeKind.RECTANGLE,Bounds(-50050f,-50050f,-49950f,-49950f).corners)
            .element("board",Preset(BrushType.DASHED,0xff2652cc.toInt(),4f),.71f,7)
        val initial = page.copy(elements=listOf(text,photo,rect))
        val writes = mutableListOf<PageScene>()
        val board = DocumentPaneSession("doc",initial,dirty=writes::add)
        board.erase(listOf(rect.bounds.center),6f,EraseMode.STROKE)
        assertTrue(writes.isEmpty())
        assertSame(rect,board.element(rect.id))
        val contact = listOf(Vec2(-50000f,-50062f),Vec2(-50000f,-50038f))
        board.erase(contact,6f,EraseMode.STROKE)
        assertEquals(1,writes.size)
        assertTrue(board.visible(rect.bounds).isEmpty())
        assertEquals(listOf(text,photo),board.scene.elements)
        board.undo()
        assertEquals(initial,board.scene)
        assertEquals(listOf(rect),board.visible(rect.bounds))
        board.erase(contact,6f,EraseMode.PRECISION_SPLIT)
        val parts = board.visible(rect.bounds)
        assertEquals(2,parts.size)
        for (part in parts.filterIsInstance<StrokeElement>()) {
            assertEquals(rect.brushType,part.brushType)
            assertEquals(rect.lineWidth,part.baseWidth,0f)
            assertEquals(rect.colorArgb,part.colorArgb)
            assertEquals(rect.alpha,part.alpha,0f)
            assertEquals(rect.zIndex,part.zIndex)
            assertTrue(part.points.none { (it.pos-Vec2(-50000f,-50050f)).length()<7.99f })
        }
        assertTrue(parts.all { it is StrokeElement })
        board.undo()
        assertEquals(initial,board.scene)
        board.redo()
        assertEquals(parts,board.visible(rect.bounds))
        assertNull(board.element(rect.id))
    }

    @Test fun transformsOutsideTheWritableWorldDoNotPartiallyMoveOrBreakHistory() {
        pane.lasso(area.corners)
        val clip = pane.copySelection()!!
        pane.transform(delta=Vec2(11_000_000f,0f))
        assertSame(page,pane.scene)
        assertFalse(pane.history.canUndo)
        assertFalse(pane.paste(clip,Vec2(0f,-11_000_000f)))
        assertEquals(page.renderList(),pane.visible(area))
        pane.transform(delta=Vec2(-50000f,50000f))
        assertTrue(pane.visible(area).isEmpty())
        pane.undo()
        assertEquals(page,pane.scene)
    }

    @Test fun recoloringAcrossTheBoardKeepsEveryCoordinateAndOriginalImage() {
        val far = text.copy(frame=Bounds(-50000f,-50000f,-49600f,-49700f))
        val fractional = photo.copy(frame=Bounds(1.12345f,8.963f,51.2222f,49.991f),rotation=.429f)
        val ink = stroke.copy(points=stroke.points.map { it.at(it.pos+Vec2(.1286f,-.789f)) })
        val line = shape.withHandle(2,Vec2(9.989f,12.468f))
        val source = page.copy(elements=listOf(ink,far,fractional,line))
        val board = DocumentPaneSession("doc",source)
        val extent = Bounds(-51000f,-51000f,200f,200f)
        board.lasso(extent.corners)
        assertEquals(4,board.selected.size)
        val color = 0xff486abe.toInt()
        board.transform(color=color)
        assertSame(fractional,board.element(fractional.id))
        val expected = listOf(ink.copy(colorArgb=color),far.copy(colorArgb=color),fractional,line.copy(colorArgb=color))
        assertEquals(expected,board.scene.elements)
        assertEquals(expected.sortedWith(sceneOrder),board.visible(extent))
        board.undo()
        assertEquals(source,board.scene)
        board.redo()
        assertEquals(expected,board.scene.elements)
    }
}
