package com.inkslate.canvas

import kotlin.math.PI
import kotlin.test.*

class CanvasTest {
    private fun point(x: Float,y: Float = 0f) = StrokePoint(x,y,.2f+x/200f,x/100f,-x/200f,(1000+x).toLong())
    private fun line(id: String = "a", type: BrushType = BrushType.BALLPOINT) =
        StrokeElement(id,type,0xff123456.toInt(),2f,.7f,listOf(point(0f),point(100f)),1)
    private fun page(vararg items: SceneElement) = PageScene("p",840f,1188f,items.toList())
    private fun split(vararg path: Vec2,r: Float = 4f) =
        Eraser.erase(line(),path.toList(),r,EraseMode.PRECISION_SPLIT)

    @Test fun roundTripAllElements() {
        val box = Bounds(0f,0f,40f,24f)
        val scene = page(*BrushType.entries.map { line(it.name,it) }.toTypedArray(),
            ShapeElement("shape",box,55,1),TextElement("text",box,99,2,"中文"),
            ImageElement("photo",box,20,3,"assets/a"),ExcerptCardElement("ref",box,5,4,"e"))
        assertEquals(scene,PageCodec.decode(PageCodec.encode(scene)))
        assertEquals(page(),PageCodec.decode(PageCodec.encode(page())))
    }
    @Test fun invalidHeaderVersionLengthCrcAndPoints() {
        val original = PageCodec.encode(page(line()))
        for (i in listOf(0,7,11,15,original.lastIndex)) {
            val bad = original.copyOf()
            bad[i] = (bad[i].toInt() xor 2).toByte()
            assertFails { PageCodec.decode(bad) }
        }
        assertFails { PageCodec.decode(original.copyOf(12)) }
        assertFails { point(3f).copy(pressure = Float.NaN) }
        assertFails { page(line(),line()) }
    }
    @Test fun variableWidthAndSmoothCaps() {
        val pen = line(type = BrushType.FOUNTAIN_PEN)
        assertTrue(Brush.width(pen,point(0f)) < Brush.width(pen,point(100f)))
        assertTrue(Brush.width(pen,point(0f).copy(pressure=0f)) > 0f)
        val raw = listOf(point(0f),point(20f,5f),point(60f))
        val smoothed = Brush.smooth(raw)
        assertEquals(raw.first(),smoothed.first())
        assertEquals(raw.last(),smoothed.last())
        assertTrue(Brush.ribbon(pen,smoothed).size > smoothed.size*2)
        assertEquals(Brush.width(line(),raw.first()),Brush.width(line(),raw.last()))
    }
    @Test fun indexCrudAndBoundaries() {
        val index = SpatialIndex(10f)
        val box = Bounds(-4f,-4f,0f,0f)
        index.insert("i",box)
        assertEquals(setOf("i"),index.queryCircle(Vec2(3f,4f),5f))
        assertTrue(index.queryCircle(Vec2(4f,4f),5f).isEmpty())
        assertEquals(setOf("i"),index.queryPolygon(box.corners))
        index.update("i",Bounds(20f,20f,40f,40f))
        assertTrue(index.queryRect(box).isEmpty())
        index.remove("i")
        assertTrue(index.queryRect(Bounds(-1e5f,-1e5f,1e5f,1e5f)).isEmpty())
        index.insert("big",Bounds(-1e5f,-1e5f,1e5f,1e5f))
        assertEquals(setOf("big"),index.queryRect(box))
    }
    @Test fun thousandsOfIndexedStrokes() {
        val elements = List(3000) { i -> line("$i").copy(points = listOf(point(0f,i*5f),point(100f,i*5f))) }
        val index = SpatialIndex().apply { rebuild(elements) }
        repeat(1000) {
            val y = it*15f
            assertEquals(setOf("${it*3}"),index.queryRect(Bounds(0f,y,100f,y+1)))
        }
        assertEquals(3000,index.queryRect(Bounds(-10f,-10f,200f,20000f)).size)
    }
    @Test fun exactSplitAndInterpolatedAttributes() {
        val pieces = split(Vec2(50f,-80f),Vec2(50f,80f))
        assertEquals(2,pieces.size)
        assertEquals(45f,pieces.first().points.last().x,.001f)
        assertEquals(55f,pieces.last().points.first().x,.001f)
        val cut = pieces.first().points.last()
        assertEquals(.425f,cut.pressure,.0001f)
        assertEquals(.45f,cut.tiltX,.0001f)
        assertEquals(-.225f,cut.tiltY,.0001f)
        assertEquals(1045L,cut.timestampMs)
        pieces.forEach { assertEquals(line().copy(id=it.id,points=it.points),it) }
    }
    @Test fun multipleCutsEdgeCompleteMissAndDots() {
        val pieces = split(Vec2(25f,-30f),Vec2(25f,30f),Vec2(75f,30f),Vec2(75f,-30f))
        assertEquals(3,pieces.size)
        assertTrue(pieces.all { it.points.distinct().size > 1 && it.points.all { p -> p.x.isFinite() } })
        assertEquals(5f,split(Vec2(0f,0f)).single().points.first().x,.001f)
        assertTrue(split(Vec2(50f,0f),r=60f).isEmpty())
        assertEquals(line(),split(Vec2(110f,10f)).single())
        val dot = line().copy(points = listOf(point(20f)))
        assertTrue(Eraser.erase(dot,listOf(Vec2(20f,0f)),1f,EraseMode.PRECISION_SPLIT).isEmpty())
        assertTrue(Eraser.erase(line(),listOf(Vec2(25f,0f)),1f,EraseMode.STROKE).isEmpty())
    }
    @Test fun undoGestureRedoAndIndependentPanes() {
        val updates = mutableListOf<PageScene>()
        val initial = page(line(),line("b"))
        val a = DocumentPaneSession("doc",initial) { updates.add(it) }
        val b = DocumentPaneSession("doc",initial)
        assertNotEquals(a.sessionId,b.sessionId)
        a.erase(listOf(Vec2(25f,0f)),3f,EraseMode.PRECISION_SPLIT)
        assertEquals(4,a.scene.elements.size)
        a.undo()
        assertEquals(initial,a.scene)
        assertFalse(a.history.canUndo)
        a.redo()
        assertEquals(4,a.scene.elements.size)
        a.undo()
        a.add(line("new"))
        assertFalse(a.history.canRedo)
        assertEquals(5,updates.size)
        a.viewport = a.viewport.pan(Vec2(10f,20f))
        a.tools = a.tools.copy(stylusOnly=false)
        assertEquals(initial,b.scene)
        assertTrue(b.tools.stylusOnly)
        assertNotEquals(a.viewport,b.viewport)
        assertFalse(b.history.canUndo)
    }
    @Test fun boundedHistory() {
        val a = DocumentPaneSession("doc",page())
        repeat(110) { a.add(line("$it")) }
        repeat(120) { a.undo() }
        assertEquals(10,a.scene.elements.size)
        repeat(120) { a.redo() }
        assertEquals(110,a.scene.elements.size)
    }
    @Test fun lassoCrossingTransformsAndUndo() {
        val a = DocumentPaneSession("doc",page(line()))
        a.lasso(Bounds(45f,-4f,55f,4f).corners)
        assertEquals(setOf("a"),a.selected)
        a.transform(Vec2(0f,10f),2f,(PI/2).toFloat(),55)
        val s = a.scene.elements.single() as StrokeElement
        assertEquals(55,s.colorArgb)
        assertEquals(4f,s.baseWidth)
        assertEquals(110f,s.points.last().y,.001f)
        a.transform(duplicate=true)
        assertEquals(2,a.scene.elements.size)
        a.deleteSelection()
        assertEquals(1,a.scene.elements.size)
        repeat(3) { a.undo() }
        assertEquals(page(line()),a.scene)
    }
    @Test fun viewportAnchorAndClamps() {
        val view = ViewportTransform(2f,Vec2(12f,18f))
        val pivot = Vec2(90f,66f)
        assertEquals(pivot,view.zoom(3f,pivot).screen(view.world(pivot)))
        assertEquals(ViewportTransform.MIN,view.zoom(.0001f,pivot).scale)
        assertEquals(ViewportTransform.MAX,view.zoom(999f,pivot).scale)
    }
}
