package com.inkslate.notes

import com.inkslate.canvas.*
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class SmartInkTest {
    private val page = PageScene("study",800f,1000f)
    private val marker = Preset(BrushType.HIGHLIGHTER,0xffe3af31.toInt(),18f,.53f)
    private fun point(x: Float,y: Float,time: Long) = StrokePoint(x,y,.6f,.1f,.3f,time)

    private val target = ShapeElement("line",Bounds(120f,56f,122f,168f),0xff303030.toInt(),0)
    private val scrub = List(5) { i -> point(if (i%2==0) 50f else 184f,100f+3*i,i*70L) }

    @Test fun tapeIgnoresPressurePredictionAndScrubDetectionAndSnapsInEitherDirection() {
        val style = TapePreset(46f,0xffffbc70.toInt(),TapeStyle.STRIPED)
        for (degrees in listOf(0.0,5.9,6.0,6.1,90.0,173.9,174.0,175.0,180.0)) for (sign in listOf(1,-1)) {
            val pane = DocumentPaneSession("book",page.copy(elements=listOf(target)))
            pane.tools = PenBox(tool=Tool.TAPE)
            val a = point(350f,410f,0)
            val angle = Math.toRadians(degrees*sign)
            val b = point(a.x+250*cos(angle).toFloat(),a.y+250*sin(angle).toFloat(),300)
            val input = InkGesture(pane,Tool.TAPE,a.pos,1f,1f,writing=WritingOptions(tape=style))
            input.append(a)
            assertNull((input.preview(null) as Preview.Strip).element)
            assertFalse(input.frontInk)
            assertFalse(input.canHold)
            scrub.forEach(input::append)
            input.append(b)
            val tape = (input.preview(point(0f,0f,320)) as Preview.Strip).element as TapeElement
            assertTrue(input.finish())
            assertEquals(listOf(target,tape),pane.scene.elements)
            assertEquals(style.color,tape.colorArgb)
            assertEquals(style.width,tape.height,.001f)
            assertEquals(style.style,tape.style)
            assertFalse(tape.revealed)
            val flat = degrees <= 6.0 || degrees >= 174.0
            val end = if (flat) b.copy(y=a.y) else b
            val mid = (a.pos+end.pos)*.5f
            assertEquals(mid.x,tape.frame.center.x,.001f)
            assertEquals(mid.y,tape.frame.center.y,.001f)
            assertEquals(flat,tape.rotation==0f)
            assertEquals((end.pos-a.pos).length(),tape.width,.001f)
            pane.undo()
            assertEquals(listOf(target),pane.scene.elements)
            assertFalse(pane.history.canUndo)
        }
        val pane = DocumentPaneSession("book",page)
        val tap = InkGesture(pane,Tool.TAPE,Vec2(100f,120f),1f,1f)
        tap.append(point(100f,120f,0))
        tap.append(point(100.4f,120f,20))
        assertFalse(tap.finish())
        assertFalse(pane.history.canUndo)
    }

    @Test fun missesDisabledAndInterruptedScrubsRemainInkWhileExcludedToolsNeverScrub() {
        for (mode in listOf("empty","off","stop","miss","marker","straight","laser","lasso","held","cancel","scene")) {
            val before = when (mode) {
                "empty" -> page
                "miss" -> page.copy(elements=listOf(target.copy(frame=Bounds(12f,22f,270f,201f))))
                else -> page.copy(elements=listOf(target))
            }
            val pane = DocumentPaneSession("book",before)
            val pen = when (mode) {
                "straight","marker" -> marker
                "laser" -> Preset(BrushType.LASER)
                else -> Preset()
            }
            val input = InkGesture(pane,if (mode=="lasso") Tool.LASSO else Tool.INK,scrub.first().pos,1f,1f,
                heldPreset=pen,writing=WritingOptions(highlighterStraighten=mode=="straight",
                    stabilizer=2,scribbleErase=mode!="off"))
            if (mode=="held") {
                for (i in 0..9) input.append(point(50f+14*i,100f,i.toLong()))
                assertTrue(input.hold())
            }
            scrub.forEach(input::append)
            if (mode=="scene") pane.add(target.copy(id="late"))
            if (mode=="cancel") input.cancel() else input.finish(inkOnly=mode=="stop")
            assertFalse(mode,input.erasedByScribble)
            assertTrue(mode,pane.scene.elements.containsAll(before.elements))
            when (mode) {
                "cancel","laser","lasso" -> assertEquals(before,pane.scene)
                "held" -> assertTrue(pane.scene.elements.last() is ShapeElement)
                else -> assertTrue(mode,pane.scene.elements.last() is StrokeElement)
            }
        }
    }

    @Test fun threeQuickReversalsRemoveOnlyExistingIntersectedInkInOneUndo() {
        for (brush in listOf(BrushType.FOUNTAIN_PEN, BrushType.BALLPOINT, BrushType.DASHED)) {
            val pane = DocumentPaneSession("book",page.copy(elements=listOf(target)))
            val input = InkGesture(pane,Tool.INK,scrub.first().pos,1f,1f,
                heldPreset=Preset(brush),writing=WritingOptions(stabilizer=2))
            scrub.forEach(input::append)
            assertTrue(input.finish())
            assertEquals("$brush must consume the gesture and the hit",emptyList<SceneElement>(),pane.scene.elements)
            pane.undo()
            assertEquals(listOf(target),pane.scene.elements)
            assertFalse(pane.history.canUndo)
            pane.redo()
            assertTrue(pane.visible(target.bounds).isEmpty())
        }
    }

    @Test fun strongFilteringCannotHideAContactAtTheRawReversalTip() {
        // The existing dot touches only a sharp reversal. A detector using the live
        // filtered coordinates instead of the parallel hardware samples would miss.
        for (hz in listOf(60,90,120,240)) for (unit in listOf(.25f,1f,4f)) {
            val steps = (hz*.12f).roundToInt()
            val raw = List(steps*4+1) { n ->
                val f = abs(n%(steps*2)-steps).toFloat()/steps
                point((145-45*f)*unit,100*unit,(1000L*n)/hz)
            }
            val dot = StrokeElement("edge",BrushType.BALLPOINT,-1,unit,1f,listOf(raw[steps]),0)
            val pane = DocumentPaneSession("book",page.copy(elements=listOf(dot)))
            val pen = Preset(BrushType.BALLPOINT,width=unit)
            pane.tools = PenBox(preset=pen)
            val gesture = InkGesture(pane,Tool.INK,raw.first().pos,1f,1f/unit,
                writing=WritingOptions(stabilizer=2))
            raw.forEach(gesture::append)
            val live = (gesture.preview(null) as Preview.Trace).batch.points
            val distance = (dot.points.single().x-live.maxOf { it.x })/unit
            println("$hz Hz unit=$unit raw-only contact, nearest filtered x gap=$distance dp")
            assertTrue(distance>1f)
            assertFalse(pane.eraseScribble(live,unit,unit))
            assertTrue(gesture.finish())
            assertTrue(gesture.erasedByScribble)
            assertTrue(pane.scene.elements.isEmpty())
            pane.undo()
            assertEquals(listOf(dot),pane.scene.elements)
        }
    }

    @Test fun strongFreeMarkerFollowsTheFilteredPathAndHoldStillRecognizesOrdinaryLines() {
        for (pen in listOf(marker,Preset(),Preset(BrushType.BALLPOINT),Preset(BrushType.DASHED))) {
            val pane = DocumentPaneSession("book",page)
            pane.tools = PenBox(preset=pen)
            val points = List(60) { i -> point(22f+2*i,140f+if (i%2==0) 1f else -1f,i*8L) }
            fun write() = InkGesture(pane,Tool.INK,points.first().pos,1f,1f,
                writing=WritingOptions(highlighterStraighten=false,stabilizer=2)).apply { points.forEach(::append) }
            val free = write()
            val trace = free.preview(null) as Preview.Trace
            assertNotEquals(points,trace.batch.points)
            assertTrue(free.finish())
            val path = (pane.scene.elements.single() as StrokeElement).points
            assertEquals(points.last(),path.last())
            assertEquals(trace.batch.points.dropLast(1),path.dropLast(1))
            val held = write()
            assertTrue(held.hold())
            assertTrue(held.finish())
            val item = pane.scene.elements.last()
            if (pen==marker) {
                assertEquals(2,(item as StrokeElement).points.size)
                assertEquals(marker.markerOpacity,item.alpha,0f)
            } else assertEquals(ShapeKind.LINE,(item as ShapeElement).figure.kind)
        }
    }

    @Test fun defaultStabilizerSuppressesSlowJitterInLiveBatchesAndSettlesAtTheLift() {
        val pane = DocumentPaneSession("book",page)
        val raw = List(40) { i -> point(20f+i,100f+if (i%2==0) 1f else -1f,i*10L).copy(pressure=(i+1)/40f) }
        val gesture = InkGesture(pane,Tool.INK,raw.first().pos,1f,1f)
        val preview = raw.map {
            gesture.append(it)
            (gesture.preview(null) as Preview.Trace).batch.points.single()
        }
        val jitter = preview.drop(5).map { abs(it.y-100) }.average()
        println("Default mean live deviation = $jitter dp")
        assertTrue(jitter < .70)
        assertTrue(gesture.finish())
        val committed = (pane.scene.elements.single() as StrokeElement).points
        assertEquals(raw.last(),committed.last())
        assertEquals(preview.dropLast(1),committed.dropLast(1))
        assertEquals(raw.map { it.pressure },committed.map { it.pressure })
        assertEquals(raw.map { it.timestampMs },committed.map { it.timestampMs })
    }

    @Test fun bothHorizontalDirectionsSnapThroughSixDegreesAndUseTheCurrentRealTip() {
        for (degrees in listOf(0.0,5.9,6.0,6.1,90.0,173.9,174.0,175.0,180.0)) for (sign in listOf(1,-1)) {
            val pane = DocumentPaneSession("book",page)
            pane.tools = PenBox(preset=marker)
            val angle = Math.toRadians(sign*degrees)
            val a = point(350f,410f,0)
            val b = point(a.x+250*cos(angle).toFloat(),a.y+250*sin(angle).toFloat(),60)
            val snapped = degrees<=6 || degrees>=174
            val end = if (snapped) b.copy(y=a.y) else b
            val input = InkGesture(pane,Tool.INK,a.pos,1f,1f)
            input.append(a)
            assertNull((input.preview(null) as Preview.Strip).element)
            input.append(point(300f,123f,20))
            input.append(b)
            val preview = input.preview(point(7f,7f,80)) as Preview.Strip
            assertEquals(listOf(a,end),(preview.element as StrokeElement).points)
            assertTrue(input.finish())
            assertEquals(preview.element,pane.scene.elements.single())
        }
    }

    @Test fun tapsAndNearZeroMarkersNeverCreateDotsOrPolluteHistory() {
        val pane = DocumentPaneSession("book",page)
        pane.tools = PenBox(preset=marker)
        val a = point(60f,120f,0)
        for (end in listOf(a,a.copy(x=60.4f,timestampMs=50))) {
            val input = InkGesture(pane,Tool.INK,a.pos,1f,1f)
            input.append(a)
            input.append(end)
            assertFalse(input.finish())
            assertFalse(pane.history.canUndo)
            assertTrue(pane.scene.elements.isEmpty())
        }
    }

    @Test fun defaultMarkerCommitsOnlyTheRealEndpointsWithHorizontalSnapAndOriginalOpacity() {
        val pane = DocumentPaneSession("book",page)
        pane.tools = PenBox(preset=marker)
        val start = point(100f,160f,0)
        val input = InkGesture(pane,Tool.INK,start.pos,1f,1f)
        input.append(start)
        input.append(point(160f,185f,50))
        input.append(point(260f,171f,100))
        assertTrue(input.finish())
        val stroke = pane.scene.elements.single() as StrokeElement
        assertEquals(listOf(start,point(260f,160f,100)),stroke.points)
        assertEquals(marker.color,stroke.colorArgb)
        assertEquals(marker.width,stroke.baseWidth,0f)
        assertEquals(marker.markerOpacity,stroke.alpha,0f)
        assertTrue(stroke.underlay)
        pane.erase(listOf(Vec2(175f,160f)),3f,EraseMode.STROKE,highlighterOnly=true)
        assertTrue(pane.scene.elements.isEmpty())
        pane.undo()
        assertEquals(stroke,pane.scene.elements.single())
    }
}
