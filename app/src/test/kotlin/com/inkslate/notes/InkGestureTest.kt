package com.inkslate.notes

import com.inkslate.canvas.*
import com.inkslate.storage.*
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class InkGestureTest {
    @get:Rule val temp = TemporaryFolder()
    private val page = PageScene("a",800f,900f)
    private val a = StrokePoint(100f,100f,.34f,.1f,.2f,5)
    private val b = StrokePoint(140f,160f,.5f,.12f,.23f,6)
    private val future = StrokePoint(220f,189f,.6f,.4f,.3f,7)
    private val selectedStroke = StrokeElement("original",BrushType.BALLPOINT,9,8f,1f,listOf(a,b),0)
    private fun selected() = DocumentPaneSession("book",page.copy(elements=listOf(selectedStroke))).apply {
        tools = PenBox(tool=Tool.LASSO)
        lasso(Bounds(0f,0f,250f,250f).corners)
    }

    @Test fun lifecycleQueuesOnlyRealSamplesBeforeSingleWaitAndDoesNotDuplicateOnSecondStop() {
        val io = CoroutineScope(SupervisorJob()+Dispatchers.IO)
        try {
            val store = AtomicPageFileStore(temp.root)
            val events = CopyOnWriteArrayList<String>()
            val writer = PageWriter(io,{ doc,p ->
                store.write(doc,p)
                events.add("synced")
            },{ throw it })
            val pane = DocumentPaneSession("book",page) {
                events.add("queued")
                writer.dirty("book",it)
            }
            val input = InkGesture(pane,Tool.INK,a.pos,1f,1f)
            input.append(a)
            val first = input.preview(future) as Preview.Trace
            input.append(b)
            val next = input.preview(future) as Preview.Trace
            assertEquals(listOf(a),first.batch.points)
            assertEquals(listOf(b),next.batch.points)
            assertEquals(future,next.prediction)
            val lifecycle = EditorLifecycle()
            lifecycle.attach { input.finish(inkOnly=true) }
            lifecycle.stop {
                events.add("wait")
                assertEquals(FlushResult.SAVED,writer.flushBlocking())
                events.add("returned")
            }
            assertEquals(listOf("queued","wait","synced","returned"),events.toList())
            val saved = checkNotNull(store.read("book","a").scene)
            assertEquals(pane.scene,saved)
            assertEquals(listOf(a,b),(saved.elements.single() as StrokeElement).points)
            lifecycle.stop { assertEquals(FlushResult.SAVED,writer.flushBlocking()) }
            assertEquals(1,events.count { it == "synced" })
            assertEquals(1,pane.scene.elements.size)
        } finally { io.cancel() }
    }

    @Test fun detachOfReplacedViewAndFailureDuringFinishStillRunTheBarrierExactlyOnce() {
        val lifecycle = EditorLifecycle()
        var calls = 0
        val old: () -> Unit = { fail("stale view") }
        val current: () -> Unit = { throw IllegalStateException("finish failed") }
        lifecycle.attach(old)
        lifecycle.attach(current)
        lifecycle.detach(old)
        assertThrows(IllegalStateException::class.java) { lifecycle.stop { calls++ } }
        assertEquals(1,calls)
        lifecycle.detach(current)
        lifecycle.stop { calls++ }
        assertEquals(2,calls)
    }

    @Test fun cancelledPenAndInterruptedNonInkOperationsCannotEditThePage() {
        for (tool in Tool.entries) {
            val pane = selected()
            pane.tools = pane.tools.copy(tool=tool)
            val original = pane.scene
            val gesture = InkGesture(pane,tool,a.pos,2f,1f)
            gesture.append(a)
            gesture.append(b)
            if (tool == Tool.INK) gesture.cancel()
            assertFalse(gesture.finish(inkOnly=true))
            assertFalse(gesture.finish())
            assertSame(original,pane.scene)
            assertFalse(pane.history.canUndo)
        }
    }

    @Test fun draggedBoxErasesBothPreviousAndNewPositionWithoutDrawingLassoOrChangingDataUntilUp() {
        val pane = selected()
        val original = pane.scene
        val bounds = checkNotNull(pane.selectionBounds())
        val input = InkGesture(pane,Tool.LASSO,a.pos,1f,2f)
        assertTrue(input.dragSelection)
        val selection = SelectionGeometry().also { it.begin(1) }
        fun draw(point: StrokePoint): FrontPlan {
            input.append(point)
            val preview = input.preview(null)
            assertTrue(preview is Preview.Drag)
            val packet = Segment(1,ViewportTransform(2f),800f,900f,preview,false)
            assertNull(FrontGeometry().apply { begin(1) }.plan(packet))
            return checkNotNull(selection.plan(packet))
        }
        assertEquals(bounds,draw(a).selection)
        val next = draw(b)
        assertTrue(next.parts.isEmpty())
        val moved = checkNotNull(next.selection)
        assertEquals(bounds.center+(b.pos-a.pos),moved.center)
        assertTrue((bounds.corners+moved.corners).all { it in next.dirty })
        val last = draw(future)
        assertTrue(moved.expand(1f).corners.all { it in last.dirty })
        assertSame(original,pane.scene)
        assertTrue(input.finish())
        assertEquals(last.selection,pane.selectionBounds())
        pane.undo()
        assertEquals(original,pane.scene)
        assertFalse(pane.history.canUndo)
    }

    @Test fun turnGripHitAreaAndPreviousAndCurrentDamageStayConstantInScreenDp() {
        val start = SelectionFrame(Bounds(100f,200f,300f,300f),45f)
        val end = start.moved(Vec2(400f,0f),1f,0f)
        for (scale in listOf(.2f,1f,7f)) for (density in listOf(1f,2.5f)) {
            val unit = density/scale
            val geometry = SelectionGeometry().apply { begin(4) }
            fun plan(pose: SelectionFrame,seq: Int): Bounds {
                val grip = pose.handle(TURN_GAP_DP*unit)
                assertTrue(pose.hitTurn(grip+Vec2(17.9f*unit,0f),unit))
                assertFalse(pose.hitTurn(grip+Vec2(18.1f*unit,0f),unit))
                val preview = Preview.Drag(Bounds.of(pose.corners),seq,pose)
                return checkNotNull(geometry.plan(Segment(4,ViewportTransform(scale),800f,900f,
                    preview,false,density=density))).dirty
            }
            plan(start,1)
            val dirty = plan(end,2)
            for (pose in listOf(start,end)) {
                val grip = pose.handle(TURN_GAP_DP*unit)
                assertTrue(grip-Vec2(10f*unit,10f*unit) in dirty)
                assertTrue(grip+Vec2(10f*unit,10f*unit) in dirty)
            }
        }
    }

    @Test fun changingToolsDuringDragClearsTheSceneSelectionAndInvalidatesThePreview() {
        val pane = selected()
        val input = InkGesture(pane,Tool.LASSO,a.pos,1f,1f)
        val selection = SelectionGeometry().also { it.begin(3) }
        val frames = FrameInvalidation().apply { submitted(4,false) }
        input.append(a)
        input.append(b)
        val packet = Segment(3,ViewportTransform(),800f,900f,input.preview(null),false)
        assertNotNull(selection.plan(packet)?.selection)
        pane.tools = pane.tools.copy(tool=Tool.ERASER)
        assertFalse(frames.request(5,false,true))
        assertFalse(input.validFor(pane))
        input.cancel()
        selection.end()
        assertNull(selection.plan(packet))
        assertFalse(input.finish())
        assertNull(pane.selectionBounds())
        assertTrue(frames.request(5,false,false))
        frames.submitted(5,false)
        assertFalse(frames.pendingRedraw)
        assertEquals(selectedStroke,pane.scene.elements.single())
    }

    @Test fun lateDragPacketIsIgnoredAndCancellingRestoresOriginalBoxWithoutAnEdit() {
        val pane = selected()
        val box = pane.selectionBounds()
        val input = InkGesture(pane,Tool.LASSO,a.pos,1f,1f)
        val selection = SelectionGeometry().apply { begin(5) }
        input.append(a)
        val initial = Segment(5,ViewportTransform(),800f,900f,input.preview(null),false)
        input.append(b)
        val moved = initial.copy(preview=input.preview(null))
        assertNotNull(selection.plan(moved)?.selection)
        assertNull(selection.plan(initial))
        input.cancel()
        selection.end()
        assertNull(selection.plan(moved))
        assertEquals(box,pane.selectionBounds())
        assertFalse(pane.history.canUndo)
    }

    @Test fun switchingToPenOnlyModeCancelsAnInFlightFingerStroke() {
        val pane = DocumentPaneSession("book",page).apply { tools = PenBox(stylusOnly=false) }
        val input = InkGesture(pane,Tool.INK,a.pos,1f,1f)
        input.append(a)
        pane.tools = pane.tools.copy(stylusOnly=true)
        assertFalse(input.validFor(pane))
        assertFalse(input.finish())
        assertTrue(pane.scene.elements.isEmpty())
    }

    @Test fun newLassoOutsideSelectionTracesAndASelectionReplacementInvalidatesOldDrag() {
        val pane = selected()
        val start = a.copy(x=3f)
        val lasso = InkGesture(pane,Tool.LASSO,start.pos,1f,1f)
        lasso.append(start)
        assertTrue(lasso.preview(null) is Preview.Trace)
        lasso.cancel()
        val drag = InkGesture(pane,Tool.LASSO,a.pos,1f,1f)
        drag.append(a)
        assertFalse(drag.validFor(selected()))
        pane.transform(duplicate=true)
        assertFalse(drag.validFor(pane))
        assertFalse(drag.finish())
    }

    @Test fun coalescedOrOutOfOrderCallbacksRecoverRealInputWithoutStalePredictions() {
        val input = InkGesture(DocumentPaneSession("book",page),Tool.INK,a.pos,1f,1f)
        val front = FrontGeometry().apply { begin(7) }
        fun sample(point: StrokePoint,prediction: StrokePoint?): Segment {
            input.append(point)
            return Segment(7,ViewportTransform(),800f,900f,input.preview(prediction),false)
        }
        val delayed = sample(a,future)
        val second = sample(b,null)
        val recovered = checkNotNull(front.plan(second))
        assertEquals(Brush.part(listOf(a,b)),recovered.parts.single())
        assertNull(front.plan(delayed))
        assertNull(front.plan(second))
        val c = b.copy(y=190f,timestampMs=8)
        val d = b.copy(x=88f,timestampMs=9)
        sample(c,future.copy(x=300f,timestampMs=12))
        val latest = checkNotNull(front.plan(sample(d,null)))
        assertEquals(Brush.part(listOf(a,b,c,d)),latest.parts.single())
        assertFalse(Vec2(300f,189f) in latest.dirty)
    }

    @Test fun finalHighlighterUsesSameContinuousSamplesAndOpacityAsPreview() {
        val pane = DocumentPaneSession("book",page).apply {
            tools = PenBox(preset=Preset(BrushType.HIGHLIGHTER,0xffebbb12.toInt(),22f),stylusOnly=false)
        }
        val gesture = InkGesture(pane,Tool.INK,a.pos,2f,1f,writing=WritingOptions(highlighterStraighten=false))
        gesture.append(a)
        gesture.append(b)
        val preview = gesture.preview(null) as Preview.Trace
        assertTrue(gesture.finish())
        val stroke = pane.scene.elements.single() as StrokeElement
        assertEquals(preview.batch.points,stroke.points)
        assertEquals(preview.style.alpha,stroke.alpha,0f)
        assertEquals(preview.style.pen,Preset(stroke.brushType,stroke.colorArgb,stroke.baseWidth))
        val eraser = InkGesture(pane,Tool.ERASER,a.pos,2f,1f)
        eraser.append(a)
        assertEquals(.32f,(eraser.preview(null) as Preview.Trace).style.alpha,0f)
        assertTrue(eraser.finish())
        assertTrue(pane.scene.elements.isEmpty())
    }
}
