package com.inkslate.notes

import android.graphics.*
import android.os.Looper
import android.view.MotionEvent.*
import android.view.SurfaceView
import androidx.core.view.children
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.inkslate.canvas.*
import com.inkslate.pdf.taskAt
import com.inkslate.storage.*
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33],application=InkApplication::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class RichInkViewTest {
    private val app get() = RuntimeEnvironment.getApplication() as InkApplication
    private val store = ViewModelStore()
    private val model by lazy {
        ViewModelProvider(store,ViewModelProvider.AndroidViewModelFactory(app))[NotebookModel::class.java]
    }
    private val pane get() = model.active!!
    private fun open(board: Boolean = false): InkViewHarness {
        model.create("View",PaperSize.A4,600f,800f,PageTemplate.GRID,infinite=board)
        val limit = System.nanoTime()+TimeUnit.SECONDS.toNanos(8)
        while (model.busy || model.active == null) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.nanoTime()>limit) fail("timeout")
            Thread.yield()
        }
        return InkViewHarness(model).apply { current.present(); advance() }
    }
    @After fun close() { store.clear(); app.library.close() }
    @Test fun photoResizeAndSelectionDragNeverSubmitFrontPackets() {
        open().use { h ->
            val image = ImageElement("photo",Bounds(100f,110f,320f,370f),-1,1,"test.png")
            pane.add(image)
            model.selectElement(pane,image.id)
            h.view.update(model.revision,false)
            for ((i,p) in listOf(image.handles()[2],image.frame.center).withIndex()) {
                val a = pane.viewport.screen(p)
                val t = 1000L+i*1000
                h.event(t,ACTION_DOWN,true,a.x to a.y)
                repeat(20) { j -> h.event(t+10+j,ACTION_MOVE,true,(a.x+j*3) to (a.y+j*2)) }
                if (i == 0) assertTrue(h.view.overlay.preview is Preview.Object)
                else assertTrue(h.view.overlay.preview is Preview.Drag)
                h.event(t+40,ACTION_CANCEL,true,a.x to a.y)
                assertEquals(image,pane.selectedBox())
                assertNull(h.view.overlay.preview)
            }
            println("image/box front="+h.current.previews.groupingBy { it.preview.javaClass.simpleName }.eachCount())
            assertTrue(h.current.previews.isEmpty())
        }
    }

    @Test @Config(shadows=[TestInkTransaction::class])
    fun overlayDrawPrecedesHideAndOnlyThePostUpSceneCanRetireTheLastPose() {
        open().use { h ->
            val item = TextElement("note",Bounds(100f,110f,320f,370f),Color.BLACK,1,"hello")
            pane.add(item)
            model.selectElement(pane,item.id)
            h.view.update(model.revision,false)
            val output = h.current
            h.advance()
            output.present()
            h.advance()
            val p = pane.viewport.screen(item.handles()[2])
            h.event(1000,ACTION_DOWN,true,p.x to p.y)
            assertNull(output.painter.frame.sheets.single().hiddenId)
            h.event(1020,ACTION_MOVE,true,p.x+32 to p.y+36)
            var circles = 0
            h.view.overlay.draw(object : Canvas() {
                override fun clipRect(left: Float,top: Float,right: Float,bottom: Float) = true
                override fun drawCircle(cx: Float,cy: Float,radius: Float,paint: Paint) { circles++ }
            })
            assertTrue(circles > 0)
            h.advance()
            assertEquals(item.id,output.frames.last().sheets.single().hiddenId)
            assertNull(output.frames.last().sheets.single().selectedBox)
            val hidden = output.tickets.last()
            output.record()
            h.event(1040,ACTION_UP,true,p.x+71 to p.y+80)
            val pose = h.view.overlay.preview as Preview.Object
            assertNotEquals(item,pose.element)
            assertEquals(pane.selectedBox(),pose.element)
            assertTrue(h.view.overlay.waiting)
            assertEquals(hidden,output.tickets.last())
            output.presentRecorded()
            h.advance()
            assertTrue(output.commits.last())
            assertTrue(output.tickets.last() > hidden)
            assertNull(output.frames.last().sheets.single().hiddenId)
            assertEquals(pose.element,output.frames.last().sheets.single().selectedBox)
            output.painter.presented(hidden)
            h.advance()
            assertSame(pose,h.view.overlay.preview)
            output.record()
            output.presentRecorded()
            h.advance()
            assertNull(h.view.overlay.preview)
            assertTrue(output.previews.isEmpty())
        }
    }

    @Test fun quickSelectionUpTimeoutNewGestureToolUndoAndFocusNeverLeaveABox() {
        open().use { h ->
            val item = TextElement("move",Bounds(90f,120f,310f,350f),Color.BLACK,1,"test")
            pane.add(item)
            var time = 1000L
            fun drag(up: Boolean = true) {
                model.selectElement(pane,item.id)
                h.view.update(model.revision,false)
                val p = pane.viewport.screen(pane.selectedBox()!!.frame.center)
                h.event(time,ACTION_DOWN,true,p.x to p.y)
                h.event(time+10,ACTION_MOVE,true,p.x+19 to p.y+22)
                if (up) h.event(time+20,ACTION_UP,true,p.x+28 to p.y+32)
                assertTrue(h.view.overlay.preview is Preview.Drag)
                assertEquals(up,h.view.overlay.waiting)
                if (up) assertEquals(pane.selectionBounds(),(h.view.overlay.preview as Preview.Drag).bounds)
                time += 500L
            }
            drag()
            val old = h.current.tickets.last()
            assertNull(h.current.painter.frame.sheets.single().hiddenId)
            drag()
            val newer = h.view.overlay.preview
            h.current.painter.presented(old)
            h.advance(100)
            assertSame(newer,h.view.overlay.preview)
            assertNotNull(h.current.painter.frame.sheets.single().selected)
            h.advance(910)
            assertNull(h.view.overlay.preview)
            h.current.present()
            h.advance()
            drag()
            model.setTools(PenBox())
            h.view.update(model.revision,false)
            assertNull(h.view.overlay.preview)
            drag()
            model.edit { clearSelection() }
            h.view.update(model.revision,false)
            assertNull(h.view.overlay.preview)
            drag()
            model.edit { undo() }
            h.view.update(model.revision,false)
            assertNull(h.view.overlay.preview)
            drag(false)
            h.view.onWindowFocusChanged(false)
            assertNull(h.view.overlay.preview)
            assertTrue(h.current.previews.isEmpty())
        }
    }

    @Test fun shapeCardCropAndLassoGuidesUseOnlyTheWindowOverlayAndAbortCleanly() {
        open().use { h ->
            val bounds = Bounds(100f,110f,320f,370f)
            val line = ShapeGeometry(ShapeKind.LINE,listOf(Vec2(110f,140f),Vec2(320f,340f)))
                .element("line",Preset(BrushType.BALLPOINT,Color.BLACK,4f),1f,1)
            val card = ExcerptCardElement("c",bounds,-1,2,"excerpt",assetName="card.png")
            val photo = ImageElement("i",bounds,-1,3,"image.png")
            for (item in listOf(line,card,photo)) pane.add(item)
            var t = 1000L
            for ((item,crop) in listOf(line to null,card to null,photo to CropMode.RECTANGLE,photo to CropMode.FREEHAND)) {
                model.selectElement(pane,item.id)
                model.rich!!.crop = crop
                h.view.update(model.revision,false)
                val start = if (crop == CropMode.FREEHAND) item.frame.center else item.handles().first()
                val p = pane.viewport.screen(start)
                h.event(t,ACTION_DOWN,true,p.x to p.y)
                h.event(t+20,ACTION_MOVE,true,p.x+22 to p.y+25)
                val current = h.view.overlay.preview as Preview.Object
                assertEquals(item.id,current.element.id)
                assertEquals(crop,current.crop)
                h.view.overlay.draw(Canvas(Bitmap.createBitmap(800,1080,Bitmap.Config.ARGB_8888)))
                h.advance()
                h.event(t+40,ACTION_CANCEL,true,p.x to p.y)
                assertEquals(item,pane.selectedBox())
                assertNull(h.view.overlay.preview)
                assertNull(h.current.painter.frame.sheets.single().hiddenId)
                t += 500L
            }
            model.setTools(PenBox(tool=Tool.LASSO))
            h.startLine(t)
            assertTrue(h.view.overlay.preview is Preview.Trace)
            model.setTools(PenBox(tool=Tool.ERASER))
            h.view.update(model.revision,false)
            assertNull(h.view.overlay.preview)
            h.startLine(t+500)
            assertTrue(h.view.overlay.preview is Preview.Trace)
            h.background()
            assertNull(h.view.overlay.preview)
            assertTrue(h.current.previews.isEmpty())
        }
    }

    private fun InkViewHarness.startLine(t: Long) {
        event(t,ACTION_DOWN,true,120f to 220f)
        event(t+20,ACTION_MOVE,true,340f to 222f)
    }

    @Test fun pinchKeepsOldBitmapAndResumesPlanningOnEveryExitIncludingPageReset() {
        open(true).use { h ->
            val state = model.rich!!
            // Legacy SurfaceTexture is needed for real MotionEvents. Replace just the IO decoder.
            val calls = java.util.concurrent.CopyOnWriteArrayList<Int>()
            val decode: (String,Int) -> Bitmap = { _,edge ->
                calls.add(edge)
                Bitmap.createBitmap(edge,edge,Bitmap.Config.ARGB_8888)
            }
            org.robolectric.util.ReflectionHelpers.setField(state.images,"decode",decode)
            val photo = ImageElement("photo",Bounds(-50f,-50f,50f,50f),-1,1,"test.png")
            pane.add(photo)
            fun waitForWidth(check: (Int) -> Boolean): Bitmap {
                val limit = System.nanoTime()+TimeUnit.SECONDS.toNanos(5)
                while (true) {
                    shadowOf(Looper.getMainLooper()).idle()
                    val current = state.images.get(photo.assetName)
                    if (current != null && check(current.width)) return current
                    if (System.nanoTime()>limit) fail("image width=${current?.width} at ${pane.viewport.scale}")
                    Thread.yield()
                }
            }
            repeat(6) { i ->
                model.boardView(BoardView.HOME)
                h.view.update(model.revision,false)
                val before = waitForWidth { it == 128 }
                val baseline = calls.size
                val t = 1000L+i*1500
                h.event(t,ACTION_DOWN,false,360f to 540f)
                h.event(t+5,ACTION_POINTER_DOWN or (1 shl ACTION_POINTER_INDEX_SHIFT),false,360f to 540f,440f to 540f)
                repeat(40) { j ->
                    val dx = 40f+j*4f
                    h.event(t+10+j,ACTION_MOVE,false,400f-dx to 540f,400f+dx to 540f)
                    assertSame(before,state.images.get(photo.assetName))
                }
                assertTrue(pane.viewport.scale>3f)
                assertEquals(baseline,calls.size)
                when (i) {
                    0 -> h.event(t+60,ACTION_CANCEL,false,200f to 540f)
                    1 -> h.view.sendPointer(t+60,ACTION_UP,false,200f to 540f,flags=FLAG_CANCELED)
                    2 -> h.view.sendPointer(t+60,ACTION_MOVE,false,200f to 540f,major=600f)
                    3 -> {
                        h.event(t+60,ACTION_POINTER_DOWN or (1 shl ACTION_POINTER_INDEX_SHIFT),true,
                            200f to 540f,410f to 540f)
                        h.event(t+70,ACTION_CANCEL,true,410f to 540f)
                    }
                    4 -> {
                        h.event(t+60,ACTION_POINTER_UP or (1 shl ACTION_POINTER_INDEX_SHIFT),false,200f to 540f,600f to 540f)
                        h.event(t+65,ACTION_UP,false,200f to 540f)
                    }
                    else -> {
                        model.boardView(BoardView.CONTENT)
                        h.view.update(model.revision,false)
                    }
                }
                waitForWidth { it > 256 }
                assertEquals(baseline+1,calls.size)
                assertFalse(before.isRecycled)
            }
        }
    }

    @Test fun timerHasRadiusAndPreferenceAndOnlyRealGeometryIsSaved() {
        open().use { h ->
            assertTrue(model.settings.holdToShape)
            h.startLine(1000)
            h.advance(310)
            h.event(1320,ACTION_MOVE,true,410f to 220f)
            h.advance(280)
            h.event(1600,ACTION_MOVE,true,412f to 221f)
            h.advance(80)
            assertTrue(h.current.previews.last().preview is Preview.Trace)
            h.advance(60)
            val preview = h.view.overlay.preview as Preview.Object
            assertTrue(h.current.previews.all { it.preview is Preview.Trace })
            h.view.overlay.draw(Canvas())
            h.advance()
            assertEquals(1,h.current.cancels)
            assertNull(h.current.painter.front.plan(h.current.previews.last()))
            assertTrue(pane.scene.elements.isEmpty())
            h.event(1760,ACTION_UP,true,412f to 221f)
            assertEquals(preview.element,pane.scene.elements.single())
            h.current.present()
            h.advance()
            assertEquals(FlushResult.SAVED,model.flushBlocking(5000))
            assertEquals(pane.scene,runBlocking { app.store.read(pane.documentId,pane.pageId).scene })
            model.settings.changeHold(false)
            InkSettings(app.getSharedPreferences("pens",0)).use { assertFalse(it.holdToShape) }
            h.startLine(2200)
            h.advance(500)
            assertTrue(h.current.previews.last().preview is Preview.Trace)
            h.event(2760,ACTION_UP,true,340f to 222f)
            assertTrue(pane.scene.elements.last() is StrokeElement)
        }
    }

    @Test fun focusLossCancelAndToolChangeCannotFireAnOldHoldCallback() {
        open().use { h ->
            h.startLine(1000)
            h.advance(300)
            h.view.onWindowFocusChanged(false)
            h.advance(200)
            assertTrue(pane.scene.elements.single() is StrokeElement)
            h.view.onWindowFocusChanged(true)
            h.current.present()
            h.advance()
            h.startLine(1800)
            h.event(1900,ACTION_CANCEL,true,340f to 220f)
            h.advance(450)
            assertEquals(1,pane.scene.elements.size)
            h.startLine(2400)
            model.setTools(pane.tools.copy(tool=Tool.ERASER))
            h.view.update(model.revision,false)
            h.advance(450)
            h.event(3000,ACTION_UP,true,340f to 220f)
            assertTrue(h.current.previews.none { it.preview is Preview.Object })
            assertNull(h.view.overlay.preview)
            assertEquals(1,pane.scene.elements.size)
        }
    }

    @Test fun laserUsesOverlayFadesAndDoesNotSchedulePageWrites() {
        open().use { h ->
            model.setTools(PenBox(preset=Preset(BrushType.LASER,Color.RED,4f)))
            h.view.update(model.revision,false)
            h.advance()
            h.current.present()
            h.startLine(1000)
            h.event(1050,ACTION_UP,true,450f to 222f)
            fun brightest(): Int {
                var a = 0
                val g = object : Canvas() {
                    override fun drawPath(path: Path, paint: Paint) { a = maxOf(a,paint.alpha) }
                }
                h.view.children.filterNot { it is SurfaceView }.forEach { it.draw(g) }
                return a
            }
            val start = brightest()
            assertTrue(start >= 200)
            h.advance(1650)
            assertTrue(brightest() in 1 until start)
            h.advance(1000)
            assertEquals(0,brightest())
            assertTrue(pane.scene.elements.isEmpty())
            assertFalse(pane.history.canUndo)
            assertTrue(h.current.previews.isEmpty())
            assertEquals(FlushResult.SAVED,model.flushBlocking(5000))
            assertEquals(LoadStatus.MISSING,runBlocking { app.store.read(pane.documentId,pane.pageId).status })
        }
    }

    @Test fun tappingOnBoardCreatesAndEditsTextAndTogglesTaskWithoutAnInkDot() {
        open(true).use { h ->
            val state = model.rich!!
            state.placingText = true
            fun tap(t: Long,x: Float,y: Float) {
                h.event(t,ACTION_DOWN,true,x to y)
                h.event(t+20,ACTION_UP,true,x to y)
            }
            tap(1000,120f,180f)
            val draft = state.draft!!.element
            assertTrue(draft.x < 0f && draft.y < 0f)
            val item = draft.copy(markdownText="- [ ] Markdown 待办")
            model.saveText(item)
            model.setTools(PenBox())
            h.view.update(model.revision,false)
            val p = pane.viewport.screen(Vec2(item.x+10f,item.y+13f))
            assertEquals(0,item.taskAt(pane.viewport.world(p)))
            tap(1500,p.x,p.y)
            val checked = pane.scene.elements.single() as TextElement
            assertTrue(checked.markdownText.contains("[x]"))
            assertEquals(pane.pageId,runBlocking { model.search("[x]") }.single().pageId)
            model.edit { undo() }
            assertEquals(item,pane.scene.elements.single())
            tap(2100,p.x+75,p.y)
            tap(2250,p.x+75,p.y)
            assertEquals(item,state.draft!!.original)
            assertEquals(1,pane.scene.elements.size)
        }
    }

    @Test fun fitAndHomeCommandsReachAllQuadrantsAndRetainWorldDuringResize() {
        open(true).use { h ->
            val points = listOf(-50000f,50000f).flatMap { x -> listOf(-50000f,50000f).map { y -> Vec2(x,y) } }
            points.forEachIndexed { i,p -> pane.add(StrokeElement("s$i",BrushType.BALLPOINT,Color.RED,8f,1f,
                listOf(StrokePoint(p.x,p.y,1f,0f,0f,1)),i)) }
            h.resize(2560,1600)
            model.boardView(BoardView.CONTENT)
            h.view.update(model.revision,false)
            val view = pane.viewport
            assertTrue(view.scale < .03f)
            val inset = Bounds(23f,23f,2537f,1577f)
            assertTrue(pane.scene.contentBounds()!!.corners.all { view.screen(it) in inset })
            h.resize(1800,1200)
            assertEquals(view.scale,pane.viewport.scale,.000001f)
            assertEquals(Vec2(900f,600f),pane.viewport.screen(Vec2(0f,0f)))
            model.boardView(BoardView.HOME)
            h.view.update(model.revision,false)
            assertEquals(1f,pane.viewport.scale,.0001f)
            h.stroke(3000)
            val saved = pane.scene.elements.last() as StrokeElement
            assertTrue(saved.points.all { it.x<0 && it.y<0 })
            assertEquals(5,pane.scene.elements.size)
        }
    }

    @Test fun selectedSmallTaskCheckboxTakesTapBeforeAnOverlappingResizeHandle() {
        open(true).use { h ->
            model.beginText(pane,Vec2(-180f,-130f))
            val item = model.rich!!.draft!!.element.copy(markdownText="- [ ] 标记",fontSize=12f)
            model.saveText(item)
            assertSame(item,pane.selectedBox())
            h.view.update(model.revision,false)
            val p = pane.viewport.screen(Vec2(item.x+6f,item.y+8f))
            assertEquals(0,item.taskAt(pane.viewport.world(p)))
            h.event(1000,ACTION_DOWN,true,p.x to p.y)
            h.event(1020,ACTION_UP,true,p.x to p.y)
            val checked = pane.scene.elements.single() as TextElement
            assertEquals("- [x] 标记",checked.markdownText)
            assertEquals(item.frame,checked.frame)
            model.edit { undo() }
            assertEquals(item,pane.scene.elements.single())
        }
    }

    @Test fun overviewOutsideEncodableWorldDoesNotCrashOrClampPhantomDotsToTheMargin() {
        open(true).use { h ->
            val ends = listOf(-7_800_000f,7_800_000f)
            for ((i,p) in ends.withIndex()) pane.add(StrokeElement("e$i",BrushType.BALLPOINT,Color.RED,4f,1f,
                listOf(StrokePoint(p,0f,1f,0f,0f,1)),i))
            model.boardView(BoardView.CONTENT)
            h.view.update(model.revision,false)
            assertTrue(kotlin.math.abs(pane.viewport.world(Vec2(400f,1f)).y)>WORLD_LIMIT)
            h.event(1000,ACTION_DOWN,true,400f to 1f)
            h.event(1030,ACTION_UP,true,400f to 1f)
            assertEquals(2,pane.scene.elements.size)
            h.event(1500,ACTION_DOWN,true,400f to 540f)
            h.event(1510,ACTION_MOVE,true,401f to 542f)
            h.event(1520,ACTION_UP,true,401f to 1f)
            val dot = pane.scene.elements.last() as StrokeElement
            assertEquals(3,pane.scene.elements.size)
            assertEquals(2,dot.points.size)
            assertTrue(dot.points.all { it.pos.writable() })
        }
    }

    @Test fun firstVisibleSaveRejectionIsAlreadyRetryableForMarkdownNavigation() {
        open().use { h ->
            fun awaitStep(condition: () -> Boolean) {
                val main = shadowOf(Looper.getMainLooper())
                val limit = System.nanoTime()+TimeUnit.SECONDS.toNanos(8)
                while (!condition()) {
                    // Check the state a user sees between individual posted callbacks.
                    if (!main.isIdle) main.runOneTask() else Thread.yield()
                    if (System.nanoTime()>limit) fail("timeout ${model.notice}")
                }
            }
            model.addPage()
            awaitStep { model.index == 1 && model.active != null && !model.busy }
            h.view.update(model.revision,false)
            val current = pane
            val bad = app.filesDir.resolve("documents/${pane.documentId}/pages/${pane.pageId}.bin.tmp")
            assertTrue(bad.mkdirs())
            model.beginText(pane,Vec2(10f,10f))
            val item = model.rich!!.draft!!.element.copy(markdownText="retry me")
            model.saveText(item)
            model.jump(0)
            awaitStep { model.notice != null }
            assertSame(current,pane)
            assertFalse("An explicit retry after the save error must not be coalesced into a failed jump",model.busy)
            assertEquals(model.notice,model.navigationError)
            assertTrue(bad.renameTo(bad.resolveSibling("test-obstruction")))
            model.jump(0)
            awaitStep { model.index==0 && !model.busy }
            assertNull(model.navigationError)
            assertEquals(current.pageId,runBlocking { model.search("retry me") }.single().pageId)
            assertEquals(item,runBlocking { app.store.read(current.documentId,current.pageId).scene!!.elements.single() })
        }
    }

    @Test fun textPlacementOnVisibleNeighbourSurvivesTheDelayedFocusBarrier() {
        open().use { h ->
            fun until(test: () -> Boolean) {
                val limit = System.nanoTime()+TimeUnit.SECONDS.toNanos(8)
                while (!test()) {
                    shadowOf(Looper.getMainLooper()).idle()
                    if (System.nanoTime()>limit) fail("timeout ${model.notice}")
                    Thread.yield()
                }
            }
            model.addPage()
            until { model.index==1 && model.active!=null && !model.busy }
            model.jump(0)
            until { model.index==0 && model.sessionAt(1)!=null && !model.busy }
            h.resize(600,1800)
            h.view.update(model.revision,false)
            val next = model.sessionAt(1)!!
            val offset = next.viewport.screen(Vec2(110f,90f))
            assertTrue(offset in Bounds(0f,0f,600f,1800f))
            model.setTools(PenBox(tool=Tool.LASSO))
            model.rich!!.placingText = true
            h.event(1000,ACTION_DOWN,true,offset.x to offset.y)
            h.event(1020,ACTION_UP,true,offset.x to offset.y)
            until { model.index==1 && !model.busy }
            val draft = model.rich?.draft
            assertEquals(next.pageId,draft?.pageId)
            assertEquals(110f,draft!!.element.x,.05f)
            assertEquals(90f,draft.element.y,.05f)
            model.saveText(draft.element.copy(markdownText="next-page"))
            assertSame(next,model.active)
            assertTrue(model.sessionAt(0)!!.scene.elements.isEmpty())
            assertEquals(next.pageId,runBlocking { model.search("next-page") }.single().pageId)
            h.view.update(model.revision,false)
            model.setTools(PenBox(tool=Tool.LASSO))
            next.clearSelection()
            model.rich!!.placingText = true
            val first = model.sessionAt(0)!!
            val point = first.viewport.screen(Vec2(120f,350f))
            h.event(1600,ACTION_DOWN,false,point.x to point.y)
            h.event(1620,ACTION_UP,false,point.x to point.y)
            until { model.index == 0 }
            assertEquals(first.pageId,model.rich?.draft?.pageId)
        }
    }
}
