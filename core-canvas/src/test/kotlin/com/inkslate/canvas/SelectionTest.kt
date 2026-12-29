package com.inkslate.canvas

import kotlin.test.*

class SelectionTest {
    private val area = Bounds(0f,0f,100f,100f)
    private val icon = Bounds(10f,10f,20f,20f)
    private val stroke = StrokeElement("s",BrushType.BALLPOINT,23,2f,1f,
        listOf(StrokePoint(20f,20f,.6f,0f,0f,1)),4)
    private val elements = listOf(
        ImageElement("image",icon,9,9,"asset"), stroke,
        TextElement("text",icon,4,4,"text"),
        ExcerptCardElement("card",icon,-1,-1,"id"),
        ShapeElement("shape",icon,1,1),
        ShapeElement("outside",Bounds(120f,140f,130f,150f),77,90)
    )
    private fun selected(items: List<SceneElement> = elements) =
        DocumentPaneSession("book",PageScene("page",800f,900f,items)).apply {
            tools = PenBox(tool=Tool.LASSO)
            lasso(area.corners)
        }

    @Test fun switchingToInkOrEraserClearsSelectionWithoutEditingTheScene() {
        for (tool in listOf(Tool.INK,Tool.ERASER)) {
            val a = selected()
            val b = selected()
            val initial = a.scene
            assertEquals(5,a.selected.size)
            a.tools = a.tools.copy(stylusOnly=false)
            assertEquals(5,a.selected.size)
            a.tools = a.tools.copy(tool=tool)
            assertTrue(a.selected.isEmpty())
            assertNull(a.selectionBounds())
            assertNotNull(b.selectionBounds())
            a.tools = a.tools.copy(tool=Tool.LASSO)
            assertTrue(a.selected.isEmpty())
            assertSame(initial,a.scene)
            assertFalse(a.history.canUndo)
        }
    }

    @Test fun copiesAreOnTopInSourceOrderWithStableTiesAndAtomicUndoRedo() {
        val pane = selected()
        val scene = pane.scene
        pane.transform(duplicate=true,delta=Vec2(12f,7f))
        val copied = pane.scene
        val new = copied.elements.drop(elements.size)
        assertEquals(listOf(91,92,93,94,95),new.map { it.zIndex })
        assertEquals(listOf(ExcerptCardElement::class,ShapeElement::class,StrokeElement::class,
            TextElement::class,ImageElement::class),new.map { it::class })
        assertEquals(new.map { it.id }.toSet(),pane.selected)
        assertEquals(new,pane.visible(area).takeLast(new.size))
        assertEquals(scene.elements,copied.elements.take(elements.size))
        pane.undo()
        assertEquals(scene,pane.scene)
        assertTrue(pane.selected.isEmpty())
        pane.redo()
        assertEquals(copied,pane.scene)
    }

    @Test fun copyingTheHighestIntLayerPreservesOrderAndCanBeUndone() {
        val pane = selected(listOf(stroke.copy(zIndex=Int.MAX_VALUE),ShapeElement("a",icon,1,1)))
        val initial = pane.scene
        pane.transform(duplicate=true)
        assertEquals(listOf(1,0,2,3),pane.scene.elements.map { it.zIndex })
        assertEquals(listOf("a","s"),pane.visible(area).take(2).map { it.id })
        assertIs<StrokeElement>(pane.visible(area).last())
        pane.undo()
        assertEquals(initial,pane.scene)
        pane.redo()
        assertEquals(listOf(0,1,2,3),pane.visible(area).map { it.zIndex })
    }
}
