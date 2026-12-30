package com.inkslate.canvas

import kotlin.math.*
import kotlin.test.*

class WaveTwoCanvasTest {
    private val pen = 0xff293d5c.toInt()
    private fun stroke(id: String,brush: BrushType,y: Float=100f) =
        StrokeElement(id,brush,pen,4f,if (brush == BrushType.HIGHLIGHTER) .4f else 1f,
            listOf(StrokePoint(40f,y,.5f,0f,0f,0),StrokePoint(160f,y,.5f,0f,0f,1)),2)
    private val box = Bounds(40f,80f,160f,120f)
    private val text = TextElement("text",box,pen,4,"- [ ] task")
    private val image = ImageElement("image",box,-1,5,"photo.png")
    private val card = ExcerptCardElement("card",box,-1,6,"link",assetName="excerpt.png")
    private val shape = ShapeGeometry(ShapeKind.LINE,listOf(Vec2(40f,100f),Vec2(160f,100f)))
        .element("shape",Preset(BrushType.HIGHLIGHTER,pen,10f),.38f,3)
    private val elements = listOf(stroke("nib",BrushType.FOUNTAIN_PEN),stroke("ball",BrushType.BALLPOINT),
        stroke("dash",BrushType.DASHED),stroke("marker",BrushType.HIGHLIGHTER),shape,text,image,card)
    private val scene = PageScene("test",600f,800f,elements)

    @Test fun bothErasersFilterByBrushAndNeverByColorOrUnderlay() {
        val marker = (elements[3] as StrokeElement).copy(underlay=false)
        val initial = scene.copy(elements=elements.toMutableList().apply { set(3,marker) })
        for (mode in EraseMode.entries) {
            val saved = mutableListOf<PageScene>()
            val pane = DocumentPaneSession("doc",initial,dirty=saved::add)
            pane.tools = PenBox(tool=Tool.ERASER,eraser=mode,highlighterOnly=true)
            pane.erase(listOf(Vec2(100f,10f),Vec2(100f,190f)),Eraser.SMALL,mode)
            assertEquals(1,saved.size)
            for (element in elements.filterNot { it.id=="marker" }) assertSame(element,pane.element(element.id))
            val cut = pane.scene.elements.filterIsInstance<StrokeElement>().filter { it.brushType==BrushType.HIGHLIGHTER }
            assertEquals(if (mode==EraseMode.STROKE) 0 else 2,cut.size)
            if (cut.isNotEmpty()) {
                assertEquals(92f,cut.first().points.last().x,.001f)
                assertEquals(108f,cut.last().points.first().x,.001f)
                assertTrue(cut.all { !it.underlay && it.alpha==.4f })
            }
            val after = pane.scene
            pane.undo()
            assertEquals(initial,pane.scene)
            pane.redo()
            assertEquals(after,pane.scene)
        }
    }

    @Test fun radiusPlusHalfNibIsTheExactHitBoundaryForPresetsAndSliderEnds() {
        val ball = stroke("ball",BrushType.BALLPOINT)
        for (r in listOf(Eraser.MIN_RADIUS,Eraser.SMALL,Eraser.MEDIUM,17.5f,Eraser.LARGE,Eraser.MAX_RADIUS)) {
            val tangent = 100f+r+2f
            assertTrue(Eraser.erase(ball,listOf(Vec2(100f,tangent)),r,EraseMode.STROKE).isEmpty())
            for (mode in EraseMode.entries) {
                assertSame(ball,Eraser.erase(ball,listOf(Vec2(100f,tangent+.01f)),r,mode).single())
                assertNotEquals(listOf(ball),Eraser.erase(ball,listOf(Vec2(100f,tangent-.01f)),r,mode))
            }
        }
        for (r in listOf(0f,Float.NaN,Float.POSITIVE_INFINITY,65f)) assertFails { PenBox(eraserRadius=r) }
    }

    @Test fun allEightMagneticTargetsIncludeBothFourDegreeLimitsAcrossZero() {
        val frame=SelectionFrame(Bounds(-50f,-20f,50f,20f))
        val start=frame.handle(30f)
        for (target in 0..315 step 45) for (side in listOf(-1,1)) {
            for (offset in listOf(0f,2f,4f,4.1f,10f)) {
                val degrees=target+side*offset
                val expected=if (offset<=4f) target.toFloat() else normalizedDegrees(degrees)
                assertEquals(expected,snapDegrees(degrees),.0001f)
                val point=start.rotate(Math.toRadians(degrees.toDouble()).toFloat())
                assertEquals(expected,assertNotNull(frame.target(start,point)),.0002f)
            }
        }
        assertEquals(0f,snapDegrees(356f))
        assertEquals(0f,snapDegrees(359.99f))
        assertEquals(355.9f,snapDegrees(355.9f))
        assertNull(frame.target(start,frame.center))
        assertFails { snapDegrees(Float.NaN) }
    }

    @Test fun singleObjectsAnchorOnLocalTopAndKeepControlDistanceAtEveryScale() {
        for (element in listOf(image,text,shape,card)) {
            val pane = DocumentPaneSession("doc",scene)
            pane.selectOnly(element.id)
            val start=assertNotNull(pane.selectionFrame())
            pane.rotateSelectionTo(90f)
            val pose=assertNotNull(pane.selectionFrame())
            assertEquals(90f,pose.degrees,.001f)
            assertTrue((pose.center-start.center).length()<.001f)
            for (scale in listOf(.03f,1f,12f,44f)) {
                val grip=pose.handle(32f/scale)
                assertEquals(32f,(grip-pose.handle(0f)).length()*scale,.001f)
                assertTrue(grip.x>pose.center.x)
                assertEquals(pose.center.y,grip.y,.001f)
            }
            val rotated = pane.scene
            pane.undo()
            assertEquals(scene,pane.scene)
            pane.redo()
            assertEquals(rotated,pane.scene)
            pane.selectOnly(element.id)
            assertEquals(90f,assertNotNull(pane.selectionFrame()).degrees,.001f)
        }
    }

    @Test fun mixedTurnsKeepOnePivotAndOneHistoryRecordPerGestureAndRebuildTheIndex() {
        val initial=scene.copy(elements=elements+image.copy(id="distant",frame=box.move(Vec2(220f,110f))))
        val saves=mutableListOf<PageScene>()
        val pane=DocumentPaneSession("doc",initial,dirty=saves::add)
        pane.lasso(Bounds(0f,0f,500f,350f).corners)
        assertEquals(elements.size+1,pane.selected.size)
        val base=assertNotNull(pane.selectionFrame())
        val old=Bounds(270f,200f,280f,210f)
        assertEquals("distant",pane.visible(old).single().id)
        val positions=mutableListOf(initial)
        for (angle in listOf(315f,0f,45f,90f)) {
            pane.rotateSelectionTo(angle)
            val pose=assertNotNull(pane.selectionFrame())
            assertEquals(angle,pose.degrees,.001f)
            assertEquals(base.center,pose.center)
            assertEquals(base.box,pose.box)
            val p = pose.point(Vec2(320f,210f))
            assertEquals("distant",pane.visible(Bounds.of(listOf(p))).single().id)
            positions += pane.scene
            assertEquals(positions.lastIndex,saves.size)
        }
        assertTrue(pane.visible(old).isEmpty())
        val after=positions.last()
        for (index in positions.lastIndex-1 downTo 0) {
            pane.undo()
            assertEquals(positions[index],pane.scene)
        }
        assertFalse(pane.history.canUndo)
        assertEquals("distant",pane.visible(old).single().id)
        repeat(4) { pane.redo() }
        assertEquals(after,pane.scene)
        assertTrue(pane.visible(old).isEmpty())
    }

    @Test fun outOfRangeRotationIsRejectedBeforeAnyWrite() {
        val limit=text.copy(frame=Bounds(WORLD_LIMIT-20,20f,WORLD_LIMIT-2,400f))
        val pane=DocumentPaneSession("doc",scene.copy(elements=listOf(limit)))
        pane.selectOnly(limit.id)
        for (turn in listOf(Float.NaN,Float.POSITIVE_INFINITY,90f)) pane.rotateSelectionTo(turn)
        assertSame(limit,pane.element(limit.id))
        assertFalse(pane.history.canUndo)
    }

    @Test fun croppedOutImageCornersStillParticipateInTheMixedSelectionWorldGuard() {
        val photo=image.copy(frame=Bounds(WORLD_LIMIT-20,100f,WORLD_LIMIT-2,500f),
            cropRect=Bounds(.1f,.48f,.9f,.52f))
        val label=text.copy(frame=Bounds(WORLD_LIMIT-24,295f,WORLD_LIMIT-20,305f))
        val initial=scene.copy(elements=listOf(photo,label))
        val pane=DocumentPaneSession("doc",initial)
        pane.lasso(Bounds(WORLD_LIMIT-80,260f,WORLD_LIMIT,350f).corners)
        assertEquals(setOf(photo.id,label.id),pane.selected)
        val pose=assertNotNull(pane.selectionFrame())
        assertTrue(pose.copy(degrees=90f).corners.all(Vec2::writable))
        assertTrue(photo.handles().all(Vec2::writable))
        assertTrue(photo.handles().any { !pose.copy(degrees=90f).point(it).writable() })
        pane.rotateSelectionTo(90f)
        assertSame(initial,pane.scene)
        assertFalse(pane.history.canUndo)
    }

    @Test fun aLineStillHasItsWholeStrokeWidthAsAMoveTargetAfterRotation() {
        val pane=DocumentPaneSession("doc",scene)
        pane.selectOnly(shape.id)
        val start=assertNotNull(pane.selectionFrame())
        assertTrue(start.contains(Vec2(100f,104f)))
        pane.rotateSelectionTo(90f)
        val next=assertNotNull(pane.selectionFrame())
        assertTrue(next.contains(Vec2(104f,100f)))
        assertFalse(next.contains(Vec2(107f,100f)))
    }

    @Test fun originalWaveOneBinReadsAndReencodesByteForByteAndAllNewStylesRoundTrip() {
        val bytes=checkNotNull(javaClass.getResourceAsStream("/legacy-wave1.bin")).use { it.readBytes() }
        val old=PageCodec.decode(bytes)
        assertEquals(1,old.schemaVersion)
        val legacy=old.elements.single() as TextElement
        assertEquals(TextAlignment.LEFT,legacy.alignment)
        assertEquals(NoteFill.TRANSPARENT,legacy.fill)
        assertFalse(legacy.border)
        assertEquals(.08f,legacy.rotation)
        assertEquals(21f,legacy.fontSize)
        assertTrue(legacy.markdownText.contains("- [x] 课件"))
        assertContentEquals(bytes,PageCodec.encode(old))
        for (alignment in TextAlignment.entries) for (fill in NoteFill.entries) for (border in listOf(false,true)) {
            val styled=legacy.copy(alignment=alignment,fill=fill,border=border)
            val page=old.copy(elements=listOf(styled))
            assertEquals(page,PageCodec.decode(PageCodec.encode(page)))
        }
    }
}
