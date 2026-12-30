package com.inkslate.notes

import com.inkslate.canvas.*
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI

class RichGestureTest {
    private fun Vec2.sample(t: Long = 1) = StrokePoint(x,y,.5f,0f,0f,t)
    private val page = PageScene("sheet",600f,800f)

    @Test fun heldLineReplacesTheEntireLatestTraceAdjustsWithoutPredictedTailAndUndoesOnce() {
        for (type in listOf(BrushType.FOUNTAIN_PEN,BrushType.DASHED,BrushType.BALLPOINT)) {
            var saves = 0
            val pane = DocumentPaneSession("book",page) { saves++ }
            val pen = Preset(type,0xff123456.toInt(),3f)
            pane.tools = PenBox(preset=pen)
            val input = InkGesture(pane,Tool.INK,Vec2(20f,20f),1f,1f)
            val front = FrontGeometry().apply { begin(1) }
            fun preview() = Segment(1,ViewportTransform(),600f,800f,
                input.preview(Vec2(400f,330f).sample(999)),false)
            val damage = mutableListOf<Vec2>()
            repeat(50) {
                input.append(Vec2(20f+it*4,20f+it*.04f).sample(it.toLong()))
                val packet = front.plan(preview())
                assertNotNull(packet)
                damage += packet!!.dirty.corners
            }
            val old = preview()
            val late = preview()
            assertTrue(input.hold())
            val shape = preview()
            // The last trace includes the complete forecast. Cancelling that front layer
            // retires all of it, including any packet still queued when the shape takes over.
            val box = Bounds.of(damage+front.plan(old)!!.dirty.corners)
            assertTrue(Vec2(20f,20f) in box && Vec2(400f,330f) in box)
            assertNull(front.plan(shape))
            front.end()
            assertNull(front.plan(old))
            assertNull(front.plan(late))
            val line = (shape.preview as Preview.Object).element as ShapeElement
            assertEquals(ShapeKind.LINE,line.figure.kind)
            assertEquals(20f,line.figure.nodes.last().y,.001f)
            assertEquals(pen.brush,line.brushType)
            assertEquals(pen.color,line.colorArgb)
            assertTrue(pane.scene.elements.isEmpty())
            input.append(Vec2(210f,84f).sample(1000))
            val next = (preview().preview as Preview.Object).element as ShapeElement
            assertTrue(next.figure.nodes.last().y > 70f)
            assertTrue(input.finish())
            assertFalse(input.finish())
            assertEquals(1,saves)
            assertEquals(next,pane.scene.elements.single())
            pane.undo()
            assertEquals(page,pane.scene)
            pane.redo()
            assertEquals(next,pane.scene.elements.single())
        }
    }

    @Test fun handleChangesAreTentativeCancelSafeAndCommitToOneIndexRevision() {
        val shape = ShapeGeometry(ShapeKind.TRIANGLE,listOf(Vec2(30f,40f),Vec2(130f,40f),Vec2(70f,140f)))
            .element("triangle",Preset(),1f,1)
        val pane = DocumentPaneSession("book",page.copy(elements=listOf(shape)))
        pane.tools = PenBox(tool=Tool.LASSO)
        pane.selectOnly(shape.id)
        fun move() = InkGesture(pane,Tool.LASSO,Vec2(70f,140f),1f,2f).apply {
            append(Vec2(70f,140f).sample())
            append(Vec2(100f,260f).sample(2))
        }
        val cancelled = move()
        assertEquals(260f,(cancelled.preview(null) as Preview.Object).element.bounds.b-2f,.01f)
        assertEquals(shape,pane.element(shape.id))
        assertFalse(cancelled.finish(inkOnly=true))
        assertFalse(pane.history.canUndo)
        val saved = move()
        assertTrue(saved.finish())
        assertEquals(shape.id,pane.visible(Bounds(95f,250f,101f,261f)).single().id)
        pane.undo()
        assertEquals(shape,pane.element(shape.id))
        assertTrue(pane.visible(Bounds(95f,250f,101f,261f)).isEmpty())
        pane.redo()
        assertEquals(260f,(pane.element(shape.id) as ShapeElement).figure.nodes[2].y,.001f)
    }

    @Test fun rotatedPhotoEdgeCornerAndFreeCropAreNormalizedAtomicAndReversible() {
        val original = ImageElement("image",Bounds(10f,20f,210f,120f),-1,0,"a.png",(PI/2).toFloat())
        val pane = DocumentPaneSession("book",page.copy(elements=listOf(original)))
        pane.tools = PenBox(tool=Tool.LASSO)
        pane.selectOnly(original.id)
        fun crop(mode: CropMode,vararg points: Vec2): ImageElement {
            val p = points.map(original::toWorld)
            val input = InkGesture(pane,Tool.LASSO,p.first(),1f,2f,mode)
            p.forEach { input.append(it.sample()) }
            val preview = input.preview(null) as Preview.Object
            assertEquals(original.assetName,(preview.element as ImageElement).assetName)
            assertTrue(input.finish())
            return pane.selectedBox() as ImageElement
        }
        val left = crop(CropMode.RECTANGLE,Vec2(10f,70f),Vec2(50f,70f))
        assertEquals(.2f,left.cropRect!!.l,.0001f)
        assertEquals(0f,left.cropRect!!.t,.0001f)
        val corner = crop(CropMode.RECTANGLE,Vec2(210f,120f),Vec2(170f,90f))
        assertEquals(.8f,corner.cropRect!!.r,.0001f)
        assertEquals(.7f,corner.cropRect!!.b,.0001f)
        val poly = crop(CropMode.FREEHAND,Vec2(10f,20f),Vec2(210f,20f),Vec2(210f,120f),Vec2(10f,20f))
        assertNull(poly.cropRect)
        assertTrue(poly.cropPolygon!!.size >= 3)
        assertTrue(poly.hit(original.toWorld(Vec2(160f,45f))))
        assertFalse(poly.hit(original.toWorld(Vec2(30f,105f))))
        pane.undo()
        assertEquals(corner,pane.element(original.id))
        pane.undo()
        assertEquals(left,pane.element(original.id))
        pane.undo()
        assertEquals(original,pane.element(original.id))
        assertFalse(pane.history.canUndo)
    }

    @Test fun laserNeverDirtiesEvenOnLifecycleFinishWhileHighlightRemainsRealInk() {
        var writes = 0
        val pane = DocumentPaneSession("book",page) { writes++ }
        for (brush in listOf(BrushType.LASER,BrushType.LASER,BrushType.HIGHLIGHTER)) {
            pane.tools = PenBox(preset=Preset(brush))
            val input = InkGesture(pane,Tool.INK,Vec2(0f,0f),1f,1f)
            input.append(Vec2(0f,0f).sample())
            input.append(Vec2(200f,0f).sample(3))
            assertFalse(input.hold())
            if (brush == BrushType.LASER) {
                assertFalse(input.finish(inkOnly=true))
                assertEquals(0,writes)
                assertFalse(pane.history.canUndo)
                assertEquals(page,pane.scene)
            } else {
                assertTrue(input.finish())
                assertEquals(1,writes)
            }
        }
    }

    @Test fun collinearOrRetracedClipsCannotEraseImageButConcavityAndEvenOddLobesRemain() {
        val frame = Bounds(0f,0f,100f,100f)
        fun run(old: Bounds?,path: List<Vec2>,valid: Boolean) {
            val image = ImageElement("photo",frame,-1,0,"sample.png",cropRect=old)
            var dirty = 0
            val pane = DocumentPaneSession("doc",page.copy(elements=listOf(image))) { dirty++ }
            pane.selectOnly(image.id)
            pane.tools = PenBox(tool=Tool.LASSO)
            val input = InkGesture(pane,Tool.LASSO,path.first(),1f,1f,CropMode.FREEHAND)
            path.forEach { input.append(it.sample()) }
            input.finish()
            assertEquals(if (valid) 1 else 0,dirty)
            assertEquals(valid,pane.history.canUndo)
            if (valid) {
                val clipped = pane.selectedBox() as ImageElement
                assertTrue(clipped.hit(Vec2(50f,20f)))
                assertFalse(clipped.hit(Vec2(5f,50f)))
                pane.undo()
            }
            assertEquals(image,pane.element("photo"))
        }
        val a = Vec2(10f,10f)
        val b = Vec2(90f,10f)
        val c = Vec2(90f,90f)
        val d = Vec2(10f,90f)
        for (old in listOf(null,Bounds(.2f,.2f,.6f,.6f))) {
            run(old,listOf(a,Vec2(50f,50f),c),false)
            run(old,listOf(a,b,c,d,a,b,c,d,a),false)
            run(old,listOf(a,b,c,Vec2(50f,40f),d),true)
            run(old,listOf(a,c,d,b),true)
        }
    }

    @Test fun tappingARectangleHandleDoesNotReplaceAnExistingFreeMask() {
        val polygon = listOf(Vec2(0f,0f),Vec2(.7f,.3f),Vec2(.1f,.9f))
        val photo = ImageElement("i",Bounds(0f,0f,100f,120f),0,1,"a.png",.2f,cropPolygon=polygon)
        val pane = DocumentPaneSession("d",page.copy(elements=listOf(photo)))
        pane.tools = PenBox(tool=Tool.LASSO)
        pane.selectOnly(photo.id)
        val handle = photo.cropHandles().first()
        val tap = InkGesture(pane,Tool.LASSO,handle,1f,1f,CropMode.RECTANGLE)
        tap.append(handle.sample())
        tap.append(handle.sample(30))
        tap.finish()
        assertSame(photo,pane.selectedBox())
        assertFalse(pane.history.canUndo)
    }

    @Test fun rectangleCropAcceptsAllFourRotatedEdgesAwayFromTheirHandles() {
        val image = ImageElement("asset",Bounds(50f,60f,450f,260f),-1,1,"img.png",.55f)
        val cuts = listOf(
            Vec2(120f,60f) to Vec2(140f,80f),Vec2(450f,100f) to Vec2(410f,120f),
            Vec2(120f,260f) to Vec2(135f,240f),Vec2(50f,100f) to Vec2(90f,112f))
        for ((index,pair) in cuts.withIndex()) {
            val command = ObjectDrag.at(image,image.toWorld(pair.first),5f,CropMode.RECTANGLE)
            assertNotNull(command)
            val next = command!!.result(image.toWorld(pair.second)) as ImageElement
            val crop = next.cropRect!!
            val portions = listOf(crop.t,1f-crop.r,1f-crop.b,crop.l)
            portions.forEachIndexed { i,v -> assertEquals(if (i==index) .1f else 0f,v,.0001f) }
            assertEquals(image.frame,next.frame)
            assertEquals(image.assetName,next.assetName)
        }
    }
}
