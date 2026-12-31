package com.inkslate.notes

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent.*
import android.view.SurfaceView
import android.view.View
import androidx.core.view.children
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.inkslate.canvas.*
import com.inkslate.storage.*
import com.inkslate.pdf.taskAt
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33],application=InkApplication::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class FingerNavigationTest {
    /** Robolectric idleFor can drain a full nested Choreographer animation. Gate
     * the View's callbacks one at a time, retaining the platform fling physics. */
    private val frames = object : MotionFrames {
        override val now get() = android.os.SystemClock.uptimeMillis()
        val queue = mutableListOf<Runnable>()
        override fun post(frame: Runnable) { queue += frame }
        override fun remove(frame: Runnable) { queue.remove(frame) }
        fun tick() {
            assertTrue("one animation at a time",queue.size<=1)
            queue.removeFirstOrNull()?.run()
        }
    }

    private val app get() = RuntimeEnvironment.getApplication() as InkApplication
    private val store = ViewModelStore()
    private val model by lazy {
        ViewModelProvider(store,ViewModelProvider.AndroidViewModelFactory(app))[NotebookModel::class.java]
    }
    private val pane get() = checkNotNull(model.active)
    private val doc = DocumentEntity("motion",null,"Synthetic","A4",600f,950f,"BLANK")
    private fun await(condition: () -> Boolean) {
        val limit = System.nanoTime()+TimeUnit.SECONDS.toNanos(8)
        while (!condition()) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.nanoTime()>limit) fail("page ${model.index}: ${model.notice}")
            Thread.yield()
        }
    }
    private fun open(count: Int = 120,infinite: Boolean = false,native: Boolean = false): InkViewHarness {
        val book = if (infinite) doc.copy(type=INFINITE_CANVAS) else doc
        val rows = List(count) { PageEntity("p$it",book.id,it,book.width,book.height,if (native) "GRID" else book.defaultTemplate) }
        val dao = app.library.dao()
        runBlocking(Dispatchers.IO) {
            dao.create(book,rows.first())
            dao.applyPlan(book.id,rows.take(1),rows)
        }
        model.open(book)
        await { !model.busy && model.sessionAt(minOf(2,count-1))!=null }
        return InkViewHarness(model,lifecycle=model.life,nativeWindow=native,frames=frames).also { it.current.present(); it.advance() }
    }

    @After fun close() {
        store.clear()
        app.library.close()
    }

    private fun InkViewHarness.flick(t: Long,dx: Float = 0f,dy: Float = -32f) {
        event(t,ACTION_DOWN,false,350f to 680f)
        for (i in 1..7) event(t+10*i,ACTION_MOVE,false,(350f+i*dx) to (680f+i*dy))
        event(t+80,ACTION_UP,false,(350f+8*dx) to (680f+8*dy))
    }

    private fun InkViewHarness.tap(t: Long,p: Vec2,pen: Boolean = false) {
        event(t,ACTION_DOWN,pen,p.x to p.y)
        event(t+20,ACTION_UP,pen,p.x to p.y)
    }

    private fun InkViewHarness.frame() {
        current.present()
        advance(16)
        frames.tick()
    }

    private fun InkViewHarness.caption(): String? {
        val texts = mutableListOf<String>()
        val target = object : Canvas() {
            override fun drawText(text: String,x: Float,y: Float,paint: Paint) {
                if (" / " in text && paint.alpha>0) texts += text
            }
        }
        view.children.filter { it !is SurfaceView && it.visibility==View.VISIBLE }.forEach { it.draw(target) }
        return texts.singleOrNull()
    }

    @Test fun quickReleaseContinuesWithDecelerationAndNextDownStopsIt() {
        open().use { h ->
            h.flick(1000)
            val first = pane
            val y = first.viewport.offset.y
            val samples = mutableListOf<Float>()
            repeat(12) {
                h.frame()
                // The active sheet switches during this fling. Compare the same
                // physical point on p0 across the rebase, not two local origins.
                samples += h.current.painter.frame.sheets.single { it.pane===first }.transform.offset.y
            }
            println("FLING up=$y frame16ms=$samples")
            assertTrue(samples.distinct().size>=10)
            assertTrue(samples.zipWithNext().all { (a,b) -> b<a && a-b in 35f..55f })
            await { model.index==1 }
            assertEquals(0,model.settings.lastPage(doc.id,model.pages))
            assertTrue(samples.last()<y-60)
            assertTrue(y-samples[2]>samples[8]-samples[11])
            h.event(1500,ACTION_DOWN,false,400f to 500f)
            val stopped = pane.viewport
            repeat(15) { h.frame() }
            assertEquals(stopped,pane.viewport)
            assertEquals(1,model.settings.lastPage(doc.id,model.pages))
            h.event(1750,ACTION_CANCEL,false,400f to 500f)
            assertTrue(pane.scene.elements.isEmpty())
        }
    }

    @Test fun brakingNeverRevealsATapeThenFingerAndPenTapsWinOverZoomInkAndTasks() {
        open().use { h ->
            val task = TextElement("task",Bounds(40f,450f,280f,550f),-1,0,"- [ ] Todo")
            val tape = TapeElement("t",Bounds(38f,442f,198f,483f),-1,1)
            pane.add(task)
            pane.add(tape)
            model.refresh()
            h.view.update(model.revision,model.dark)
            h.flick(1000)
            h.frame()
            val stopped = pane.viewport
            val at = stopped.screen(Vec2(task.x+10f,task.y+13f))
            assertEquals(0,task.taskAt(stopped.world(at)))
            val late = frames.queue.single()
            h.tap(1120,at)
            assertTrue(frames.queue.isEmpty())
            late.run()
            fun checkTape(open: Boolean) {
                assertEquals(listOf(task,tape.copy(revealed=open)),pane.scene.elements)
                assertTrue(h.current.previews.isEmpty())
                assertTrue(frames.queue.isEmpty())
                assertEquals(stopped,pane.viewport)
                assertNull(model.rich!!.draft)
            }
            checkTape(false)
            h.tap(1250,at)
            checkTape(true)
            h.tap(1380,at)
            checkTape(false)
            h.tap(1510,at,pen=true)
            checkTape(true)
            h.tap(1650,at,pen=true)
            checkTape(false)
            model.setTools(pane.tools.copy(stylusOnly=false))
            h.tap(2500,at)
            checkTape(true)
            h.tap(2660,at)
            checkTape(false)
            // A long enough drag from inside a mask must retain its suppressed DOWN sample.
            h.event(3100,ACTION_DOWN,true,at.x to at.y)
            assertTrue(h.current.previews.isEmpty())
            h.event(3110,ACTION_MOVE,true,at.x+120 to at.y+15)
            val real = (h.current.previews.single().preview as Preview.Trace).batch.points
            assertEquals(stopped.world(at),real.first().pos)
            h.event(3120,ACTION_UP,true,at.x+150 to at.y+12)
            assertEquals(stopped.world(at),(pane.scene.elements.last() as StrokeElement).points.first().pos)
            assertEquals(tape,pane.element(tape.id))
        }
    }

    @Test fun tapInsideSelectedMaskStillRevealsButHandlesAndLassoMovesAlwaysOwnTheirDrag() {
        open(1).use { h ->
            val tape = TapeElement("swatch",Bounds(80f,160f,350f,220f),0xff51bbae.toInt(),0)
            pane.add(tape)
            model.selectElement(pane,tape.id)
            h.view.update(model.revision,false)
            val tr = pane.viewport
            val center = tr.screen(tape.frame.center)
            h.tap(1000,center,true)
            val open = tape.copy(revealed=true)
            assertEquals(open,pane.selectedBox())
            h.tap(1600,tr.screen(tape.handles()[2]),true)
            assertEquals(open,pane.selectedBox())
            h.event(2400,ACTION_DOWN,false,center.x to center.y)
            h.event(2420,ACTION_MOVE,false,center.x+92 to center.y)
            assertTrue(h.view.overlay.preview is Preview.Drag)
            h.event(2440,ACTION_UP,false,center.x+92 to center.y)
            val moved = pane.scene.tapes.single()
            assertEquals(92f/tr.scale,moved.x-open.x,.01f)
            assertTrue(moved.revealed)
            assertTrue(h.current.previews.isEmpty())
            model.edit { undo() }
            assertEquals(open,pane.scene.tapes.single())
            model.edit { undo() }
            assertEquals(tape,pane.scene.tapes.single())
        }
    }

    @Test fun brakingAFlingNeitherChecksATaskNorCountsAsTheFirstTapOfZoom() {
        open().use { h ->
            var clicks = 0
            h.view.setOnClickListener { clicks++ }
            val task = TextElement("task",Bounds(40f,450f,280f,550f),-1,0,"- [ ] Todo")
            pane.add(task)
            model.refresh()
            h.view.update(model.revision,model.dark)
            h.flick(1000)
            h.frame()
            val stopped = pane.viewport
            val checkbox = stopped.screen(Vec2(task.x+10f,task.y+13f))
            assertEquals(0,task.taskAt(stopped.world(checkbox)))
            val late = frames.queue.single()
            h.tap(1120,checkbox)
            assertTrue(frames.queue.isEmpty())
            late.run()
            assertEquals(stopped,pane.viewport)
            assertEquals(task,pane.scene.elements.single())
            assertEquals(0,clicks)
            h.tap(1250,checkbox)
            assertTrue((pane.scene.elements.single() as TextElement).markdownText.contains("[x]"))
            assertEquals(1,clicks)

            val blank = Vec2(510f,360f)
            h.flick(1500,dy=-15f)
            h.frame()
            assertEquals(1,frames.queue.size)
            h.tap(1620,blank)
            h.tap(1750,blank)
            assertTrue("the braking tap cannot prime zoom",frames.queue.isEmpty())
            h.tap(1880,blank)
            repeat(16) { h.frame() }
            assertEquals(2.2f,pane.viewport.scale/stopped.scale,.001f)
            assertEquals(3,clicks)
            // An interpolation is interruptible without swallowing an ordinary tap.
            h.tap(2300,blank)
            h.tap(2430,blank)
            assertEquals(1,frames.queue.size)
            h.tap(2550,blank)
            assertTrue(frames.queue.isEmpty())
            assertEquals(6,clicks)
        }
    }

    @Test fun brakingDoesNotConsumeHistoryGesturesScrubbingOrANewDrag() {
        open().use { h ->
            fun coast(t: Long) {
                h.flick(t,dy=-12f)
                h.frame()
                assertEquals(1,frames.queue.size)
            }
            h.stroke(1000)
            val ink = pane.scene.elements.single()
            coast(1500)
            h.multiTap(1620,2)
            assertTrue(pane.scene.elements.isEmpty())
            coast(2000)
            h.multiTap(2120,3)
            assertEquals(ink,pane.scene.elements.single())
            coast(2500)
            h.event(2620,ACTION_DOWN,false,h.thumb(0))
            h.event(2650,ACTION_MOVE,false,h.thumb(40))
            assertEquals("41 / 120",h.caption())
            h.event(2670,ACTION_CANCEL,false,h.thumb(40))
            assertEquals(0,model.completedJumps)
            coast(3000)
            val before = pane.viewport
            h.event(3120,ACTION_DOWN,false,420f to 450f)
            h.event(3160,ACTION_MOVE,false,420f to 530f)
            h.event(3360,ACTION_UP,false,420f to 530f)
            assertEquals(before.offset.y+80f,pane.viewport.offset.y,.001f)
            assertTrue(frames.queue.isEmpty())
        }
    }

    @Test fun fingerDoubleTapZoomsAtItsPivotThenRestoresFitWithoutInk() {
        open().use { h ->
            val initial = pane.viewport
            val p = Vec2(280f,310f)
            h.tap(1000,p)
            h.tap(1160,p)
            repeat(7) { h.frame() }
            val mid = pane.viewport.scale
            repeat(10) { h.frame() }
            val enlarged = pane.viewport
            println("DOUBLE fit=${initial.scale} half=$mid end=${enlarged.scale}")
            assertTrue(mid>initial.scale && mid<enlarged.scale)
            assertEquals(2.2f,enlarged.scale/initial.scale,.001f)
            assertTrue((initial.world(p)-enlarged.world(p)).length()<.01f)
            h.tap(2000,p)
            h.tap(2160,p)
            repeat(17) { h.frame() }
            assertEquals(initial,pane.viewport)
            assertTrue(pane.scene.elements.isEmpty() && h.current.previews.isEmpty())
        }
    }

    @Test fun pageThumbAppearsDuringVerticalReadingThenFades() {
        open().use { h ->
            assertNull(h.caption())
            h.event(1000,ACTION_DOWN,false,320f to 750f)
            h.event(1040,ACTION_MOVE,false,320f to 640f)
            h.event(1300,ACTION_UP,false,320f to 640f)
            val moving = h.caption()
            repeat(132) { h.frame() }
            println("SCROLLER moving=$moving idle=${h.caption()}")
            assertEquals("1 / 120",moving)
            assertNull(h.caption())
        }
    }

    private fun InkViewHarness.showThumb(t: Long) {
        event(t,ACTION_DOWN,false,330f to 560f)
        event(t+30,ACTION_MOVE,false,330f to 510f)
        event(t+200,ACTION_UP,false,330f to 510f)
        assertTrue(frames.queue.isEmpty())
    }

    private fun InkViewHarness.thumb(index: Int): Pair<Float,Float> {
        val dp = view.resources.displayMetrics.density
        return (view.width-18*dp) to (94*dp+(view.height-136*dp)*index/(model.pages.size-1))
    }

    @Test fun dragOnlyPreviewsPagesAndUsesOneRealSaveBarrierEvenWhenTheFirstWriteFails() {
        open().use { h ->
            val original = pane
            val obstacle = File(app.filesDir,"documents/motion/pages/p0.bin.tmp")
            assertTrue(obstacle.mkdirs())
            h.stroke(1000)
            assertTrue(original.scene.elements.single() is StrokeElement)
            fun toLast(t: Long) {
                h.showThumb(t)
                assertEquals("1 / 120",h.caption())
                val before = original.viewport
                h.event(t+210,ACTION_DOWN,false,h.thumb(0))
                for (target in listOf(40,86,119)) {
                    h.event(t+210+target,ACTION_MOVE,false,h.thumb(target))
                    assertEquals("${target+1} / 120",h.caption())
                    assertSame(original,pane)
                    assertEquals(before,original.viewport)
                    assertEquals(0,model.completedJumps)
                    assertFalse(model.busy)
                }
                h.event(t+350,ACTION_UP,false,h.thumb(119))
                assertNull(h.caption())
            }
            toLast(1500)
            await { !model.busy && model.navigationError!=null }
            assertSame(original,pane)
            assertEquals(0,model.completedJumps)
            assertTrue(obstacle.delete())
            toLast(2200)
            await { !model.busy && model.active?.pageId=="p119" }
            assertEquals(1,model.completedJumps)
            assertEquals(original.scene,runBlocking(Dispatchers.IO) { app.store.read(doc.id,"p0").scene })
            assertEquals(119,model.settings.lastPage(doc.id,model.pages))
            println("SCRUB 1→41→87→120 no interim jump, failed save stayed on p0, retry writes p0 before p119")
        }
    }

    @Test fun scrubCancellationAndSecondPointerNeverJumpOrStartAnUndoOrFling() {
        open().use { h ->
            h.stroke(1000)
            val scene = pane.scene
            repeat(6) { scenario ->
                val t = 2000L + scenario*500
                h.showThumb(t)
                h.event(t+210,ACTION_DOWN,false,h.thumb(0))
                h.event(t+220,ACTION_MOVE,false,h.thumb(40))
                assertEquals("41 / 120",h.caption())
                when (scenario) {
                    0 -> h.event(t+230,ACTION_CANCEL,false,h.thumb(40))
                    1 -> h.view.sendPointer(t+230,ACTION_UP,false,h.thumb(40),flags=FLAG_CANCELED)
                    2 -> h.view.sendPointer(t+230,ACTION_MOVE,false,h.thumb(40),major=300f)
                    3 -> {
                        h.event(t+230,ACTION_POINTER_DOWN or (1 shl ACTION_POINTER_INDEX_SHIFT),false,h.thumb(40),20f to 50f)
                        h.event(t+240,ACTION_POINTER_UP or (1 shl ACTION_POINTER_INDEX_SHIFT),false,h.thumb(40),20f to 50f)
                    }
                    4 -> h.view.onWindowFocusChanged(false)
                    5 -> {
                        model.immersive = true
                        h.view.update(model.revision,model.dark)
                    }
                }
                if (scenario>=2) h.event(t+250,ACTION_UP,false,h.thumb(119))
                if (scenario==4) h.view.onWindowFocusChanged(true)
                h.advance(20)
                assertNull("scenario=$scenario",h.caption())
                assertEquals(0,model.completedJumps)
                assertEquals(0,model.index)
                assertSame(scene,pane.scene)
                assertTrue(frames.queue.isEmpty())
            }
        }
    }

    @Test fun actualThumbPassesStylusAndEraserThroughToTheSameSheet() {
        open().use { h ->
            h.showThumb(1000)
            val (x,y) = h.thumb(0)
            assertEquals("1 / 120",h.caption())
            h.event(1300,ACTION_DOWN,true,x to y)
            assertTrue(model.life.writing)
            assertNull(h.caption())
            h.event(1310,ACTION_MOVE,true,x to y+40)
            h.event(1320,ACTION_UP,true,x to y+60)
            val stroke = pane.scene.elements.single() as StrokeElement
            assertEquals(listOf(1300L,1310L,1320L),stroke.points.map { it.timestampMs })
            assertTrue(h.current.previews.isNotEmpty())
            h.showThumb(1700)
            assertEquals("1 / 120",h.caption())
            h.view.sendPointer(1950,ACTION_DOWN,true,x to y,eraser=true)
            assertNull(h.caption())
            h.view.sendPointer(1960,ACTION_UP,true,x to y,eraser=true)
            assertTrue(pane.scene.elements.isEmpty())
            assertEquals(0,model.completedJumps)
            assertTrue(frames.queue.isEmpty())
        }
    }

    @Test fun onlyContinuousFourPageOrLongerViewsCanShowTheHandle() {
        open(count=4).use { h ->
            h.showThumb(1000)
            assertEquals("1 / 4",h.caption())
            model.immersive = true
            h.view.update(model.revision,model.dark)
            h.showThumb(1500)
            assertNull(h.caption())
            model.immersive = false
            model.toggleLayout()
            await { !model.busy && !model.continuous }
            h.view.update(model.revision,model.dark)
            h.showThumb(2000)
            assertNull(h.caption())
            h.flick(2500,dx=-28f,dy=0f)
            await { !model.busy && model.index==1 }
            assertEquals(2,model.completedJumps) // layout toggle and horizontal page turn
            assertTrue(frames.queue.isEmpty())
        }
    }

    @Test fun threePagesStillFlingButHaveNoScrubberAndStopAtBothPhysicalEnds() {
        open(count=3).use { h ->
            val top = pane.viewport
            h.flick(1000,dy=46f)
            h.frame()
            assertEquals(top,pane.viewport)
            assertTrue(frames.queue.isEmpty())
            h.flick(1200,dy=-78f)
            assertFalse(frames.queue.isEmpty())
            repeat(200) {
                h.frame()
                assertNull(h.caption())
            }
            await { model.index==2 }
            assertTrue(frames.queue.isEmpty())
            val view = pane.viewport
            assertEquals(1080f-12f,view.offset.y+doc.height*view.scale,.001f)
            assertEquals(0,model.completedJumps)
        }
    }

    @Test fun infiniteCanvasCoastsInBothAxesAndHomeStopsTheFling() {
        open(count=1,infinite=true).use { h ->
            h.flick(1000,dx=34f)
            val up = pane.viewport
            repeat(6) { h.frame() }
            assertTrue(pane.viewport.offset.x>up.offset.x+100)
            assertTrue(pane.viewport.offset.y<up.offset.y-100)
            assertNull(h.caption())
            assertEquals(0,model.index)
            model.boardView(BoardView.HOME)
            assertTrue(frames.queue.isEmpty())
            h.view.update(model.revision,model.dark)
            assertEquals(InfiniteCanvas.home(Vec2(800f,1080f)),pane.viewport)
        }
    }

    @Test fun enlargedSheetCoastsInTwoDimensionsThenCollidesWithTheLeftEdge() {
        open().use { h ->
            val pivot = Vec2(340f,420f)
            h.tap(1000,pivot)
            h.tap(1180,pivot)
            repeat(15) { h.frame() }
            val zoom = pane.viewport.scale
            h.flick(1800,dx=28f,dy=-17f)
            val up = pane.viewport.offset
            repeat(4) { h.frame() }
            assertTrue(pane.viewport.offset.x>up.x+100)
            assertTrue(pane.viewport.offset.y<up.y-60)
            repeat(100) { h.frame() }
            assertEquals(0f,pane.viewport.offset.x,0f)
            assertEquals(zoom,pane.viewport.scale,0f)
            assertTrue(frames.queue.isEmpty())
        }
    }

    @Test fun staleFramesCannotMoveAfterToolFocusSizeStopDestroyPenJumpOrDetach() {
        val h = open()
        var time = 1000L
        fun interrupt(reason: String,block: () -> Unit) {
            h.flick(time,dy=-16f)
            val late = frames.queue.single()
            time += 500
            block()
            assertTrue(reason,frames.queue.isEmpty())
            val after = pane.viewport
            late.run()
            assertEquals(reason,after,pane.viewport)
        }
        try {
            interrupt("tool") { model.setTools(pane.tools.copy(tool=Tool.ERASER)) }
            model.setTools(pane.tools.copy(tool=Tool.INK))
            interrupt("focus") { h.view.onWindowFocusChanged(false) }
            h.view.onWindowFocusChanged(true)
            interrupt("resize") { h.resize(820,1100) }
            interrupt("stop") { h.background() }
            h.foreground()
            h.advance()
            interrupt("destroy") { h.destroySurface() }
            h.recreateSurface()
            interrupt("pen") { h.event(time,ACTION_DOWN,true,300f to 500f) }
            assertTrue(model.life.writing)
            h.event(time+10,ACTION_UP,true,330f to 550f)
            time += 500
            interrupt("jump") { model.jump(70) }
            await { !model.busy && model.active?.pageId=="p70" }
            h.view.update(model.revision,model.dark)
            h.current.present()
            h.advance()
            h.flick(time)
            assertEquals(1,frames.queue.size)
        } finally {
            h.close()
        }
        assertTrue(frames.queue.isEmpty())
        assertEquals(1,model.completedJumps)
    }

    @Test fun pausedRecoveryAlsoRetiresTheAnimationAndTheScrubber() {
        open().use { h ->
            h.flick(1000)
            val stale = frames.queue.single()
            h.advance(16_000)
            assertTrue(h.history.all { it.released })
            assertTrue(h.view.children.filterIsInstance<android.widget.Button>().single().isShown)
            assertTrue(frames.queue.isEmpty())
            assertNull(h.caption())
            val stopped = pane.viewport
            stale.run()
            assertEquals(stopped,pane.viewport)
        }
    }

    @Test fun coastingAcrossASheetCannotEvictRealInkWhenSavingFails() {
        open().use { h ->
            val obstacle = File(app.filesDir,"documents/motion/pages/p0.bin.tmp")
            assertTrue(obstacle.mkdirs())
            val start = pane
            h.stroke(1000)
            h.flick(1500)
            repeat(12) { h.frame() }
            await { model.navigationError!=null }
            h.view.update(model.revision,model.dark)
            assertTrue(frames.queue.isEmpty())
            assertSame(start,pane)
            assertEquals(0,model.index)
            assertEquals(1,pane.scene.elements.size)
            assertEquals(0,model.settings.lastPage(doc.id,model.pages))
            assertTrue(obstacle.delete())
            assertEquals(FlushResult.SAVED,model.flushBlocking(5000))
            assertEquals(pane.scene,runBlocking(Dispatchers.IO) { app.store.read(doc.id,"p0").scene })
        }
    }

    private fun InkViewHarness.multiTap(t: Long,count: Int) {
        val points = Array(count) { 210f+50f*it to 240f }
        event(t,ACTION_DOWN,false,points[0])
        for (i in 1 until count)
            event(t+10*i,ACTION_POINTER_DOWN or (i shl ACTION_POINTER_INDEX_SHIFT),false,*points.copyOfRange(0,i+1))
        for (i in count-1 downTo 1)
            event(t+70-10*i,ACTION_POINTER_UP or (i shl ACTION_POINTER_INDEX_SHIFT),false,*points.copyOfRange(0,i+1))
        event(t+80,ACTION_UP,false,points[0])
    }

    @Test fun scrubRemovesTwoTargetsAsOneUndoForFingerTapsAndKeyboard() {
        open(1).use { h ->
            val tr = pane.viewport
            fun at(x: Float,y: Float) = tr.world(Vec2(x,y))
            for (x in listOf(280f,350f)) {
                val frame = Bounds.of(listOf(at(x-10,220f),at(x+10,310f)))
                pane.add(ShapeElement("s$x",frame,-1,pane.nextLayer()))
            }
            val original = pane.scene
            model.refresh()
            h.view.update(model.revision,false)
            h.event(1000,ACTION_DOWN,true,240f to 270f)
            for (i in 1..4) h.event(1000L+55*i,ACTION_MOVE,true,(if (i%2==0) 240f else 440f) to 270f)
            h.event(1240,ACTION_UP,true,240f to 270f)
            assertTrue(pane.scene.elements.isEmpty())
            h.multiTap(2000,2)
            assertEquals(original,pane.scene)
            h.multiTap(2200,3)
            assertTrue(pane.scene.elements.isEmpty())
            fun ctrl(code: Int) {
                assertTrue(model.shortcut(KeyEvent(2400L,2400L,KeyEvent.ACTION_DOWN,code,0,KeyEvent.META_CTRL_ON),false))
            }
            ctrl(KeyEvent.KEYCODE_Z)
            assertEquals(original,pane.scene)
            ctrl(KeyEvent.KEYCODE_Y)
            assertTrue(pane.scene.elements.isEmpty())
            assertTrue(frames.queue.isEmpty())
        }
    }

    @Test fun penDotsEraserFingerInkAndTapHistoryRemainIndependentOfDoubleTapAndPinch() {
        open().use { h ->
            val p = Vec2(210f,220f)
            val fit = pane.viewport
            h.tap(1000,p,true)
            h.tap(1150,p,true)
            assertEquals(2,pane.scene.elements.size)
            assertTrue(h.current.previews.isNotEmpty())
            for (t in listOf(1400L,1550L)) {
                h.view.sendPointer(t,ACTION_DOWN,true,p.x to p.y,eraser=true)
                h.view.sendPointer(t+20,ACTION_UP,true,p.x to p.y,eraser=true)
            }
            assertTrue(pane.scene.elements.isEmpty())
            model.setTools(pane.tools.copy(stylusOnly=false))
            h.tap(2000,p)
            h.tap(2160,p)
            assertEquals(2,pane.scene.elements.size)
            model.setTools(pane.tools.copy(stylusOnly=true))
            h.tap(2500,p)
            h.multiTap(2600,2)
            assertEquals(1,pane.scene.elements.size)
            h.multiTap(2720,3)
            assertEquals(2,pane.scene.elements.size)
            h.tap(2820,p)
            assertTrue(frames.queue.isEmpty())
            assertEquals(fit,pane.viewport)
            h.pinch(3000)
            assertTrue(pane.viewport.scale>fit.scale)
            assertTrue(frames.queue.isEmpty())
            assertEquals(2,pane.scene.elements.size)
        }
    }

    @Test fun checkboxAndDoubleTapTextEditingConsumeTheirTouchesBeforeZoom() {
        open().use { h ->
            val fit = pane.viewport
            val item = TextElement("text",Bounds(30f,120f,280f,220f),-1,0,"- [ ] Todo")
            pane.add(item)
            model.refresh()
            h.view.update(model.revision,model.dark)
            val box = fit.screen(Vec2(item.x+10f,item.y+13f))
            assertEquals(0,item.taskAt(fit.world(box)))
            h.tap(1000,box)
            assertTrue((pane.scene.elements.single() as TextElement).markdownText.contains("[x]"))
            h.tap(1130,box)
            assertEquals(item,pane.scene.elements.single())
            val text = box+Vec2(80f,0f)
            h.tap(1500,text)
            h.tap(1650,text)
            assertEquals(item,model.rich!!.draft!!.original)
            assertTrue(frames.queue.isEmpty())
            assertEquals(fit,pane.viewport)
            assertTrue(h.current.previews.isEmpty())
        }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun nativeCanvasPaintsTheTransientHandleAndRealTimePageCountInsideANarrowPane() {
        open(native=true).use { h ->
            h.resize(360,780)
            h.current.present()
            h.advance()
            val dir = File("../build/reports/v1.1-wave-a/samples/motion").apply { mkdirs() }
            fun capture(name: String): Bitmap {
                val bitmap = Bitmap.createBitmap(h.view.width,h.view.height,Bitmap.Config.ARGB_8888)
                val target = Canvas(bitmap)
                val painter = h.current.painter
                painter.drawScene(target,bitmap.width,bitmap.height,painter.frame)
                h.view.children.filter { it !is SurfaceView && it.visibility==View.VISIBLE }.forEach { it.draw(target) }
                dir.resolve("$name.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,it)) }
                return bitmap
            }
            h.showThumb(1000)
            val ready = capture("ready")
            h.event(1220,ACTION_DOWN,false,h.thumb(0))
            h.event(1240,ACTION_MOVE,false,h.thumb(86))
            val held = capture("drag-87")
            val (x,y) = h.thumb(86)
            assertNotEquals(ready.getPixel(x.toInt(),y.toInt()+11),held.getPixel(x.toInt(),y.toInt()+11))
            h.event(1280,ACTION_CANCEL,false,h.thumb(86))
            val idle = capture("cancelled")
            assertEquals(ready.getPixel(x.toInt(),y.toInt()+11),idle.getPixel(x.toInt(),y.toInt()+11))
            assertEquals(0,model.completedJumps)
        }
    }

    @Test fun thresholdAndInterruptionsUseTheCurrentFitAndNeverResumeAReplacedAnimation() {
        open().use { h ->
            val fit = pane.viewport
            fun stretch(t: Long,span: Float) {
                val second = 200f+span to 410f
                h.event(t,ACTION_DOWN,false,200f to 410f)
                h.event(t+5,ACTION_POINTER_DOWN or (1 shl ACTION_POINTER_INDEX_SHIFT),false,
                    200f to 410f,400f to 410f)
                h.event(t+20,ACTION_MOVE,false,200f to 410f,second)
                h.event(t+30,ACTION_POINTER_UP or (1 shl ACTION_POINTER_INDEX_SHIFT),false,200f to 410f,second)
                h.event(t+35,ACTION_UP,false,200f to 410f)
                assertTrue(frames.queue.isEmpty())
            }
            fun double(t: Long) {
                h.tap(t,Vec2(345f,333f))
                h.tap(t+147,Vec2(346f,333f))
            }
            stretch(1000,230f)
            assertEquals(1.15f,pane.viewport.scale/fit.scale,.0001f)
            double(1200)
            repeat(18) { h.frame() }
            assertEquals(2.2f,pane.viewport.scale/fit.scale,.001f)
            double(1800)
            repeat(16) { h.frame() }
            assertEquals(fit,pane.viewport)
            stretch(2500,231f)
            assertTrue(pane.viewport.scale/fit.scale>1.15f)
            double(2700)
            repeat(15) { h.frame() }
            assertEquals(fit,pane.viewport)
            double(3400)
            repeat(4) { h.frame() }
            val mid = pane.viewport
            val old = frames.queue.single()
            h.stroke(3700)
            old.run()
            repeat(15) { h.frame() }
            assertTrue(frames.queue.isEmpty())
            assertEquals(mid,pane.viewport)
            val actual = (pane.scene.elements.single() as StrokeElement).points.first().pos
            assertEquals(mid.world(Vec2(135f,155f)),actual)
        }
    }

    @Test fun aStylusInTheDockStopsMainInertiaAndTheDockNeverOwnsAFling() {
        open().use { h ->
            model.toggleZoom()
            h.view.update(model.revision,model.dark)
            InkViewHarness(model,dock=true,lifecycle=model.life,frames=frames).use { dock ->
                dock.resize(800,260)
                dock.current.present()
                dock.advance()
                // Stay outside the blue camera target.
                h.event(1000,ACTION_DOWN,false,130f to 320f)
                repeat(6) { h.event(1010L+10*it,ACTION_MOVE,false,130f to 302f-it*18f) }
                h.event(1070,ACTION_UP,false,130f to 194f)
                h.frame()
                val old = frames.queue.single()
                val view = pane.viewport
                dock.event(1300,ACTION_DOWN,true,300f to 115f)
                assertTrue(model.life.writing)
                assertNull(h.caption())
                assertTrue(frames.queue.isEmpty())
                old.run()
                dock.event(1320,ACTION_UP,true,350f to 121f)
                assertEquals(view,pane.viewport)
                assertTrue(h.current.previews.isNotEmpty() && dock.current.previews.isNotEmpty())
                assertTrue(pane.scene.elements.single() is StrokeElement)
                dock.event(2000,ACTION_DOWN,false,120f to 208f)
                dock.event(2010,ACTION_MOVE,false,120f to 147f)
                dock.event(2020,ACTION_UP,false,120f to 66f)
                assertTrue(frames.queue.isEmpty())
                assertNull(dock.caption())
            }
        }
    }

    @Test fun changingTheToolMidDragRetiresTheWholeFingerStream() {
        open().use { h ->
            h.event(1000,ACTION_DOWN,false,400f to 460f)
            h.event(1010,ACTION_MOVE,false,400f to 398f)
            val last = pane.viewport
            model.setTools(pane.tools.copy(tool=Tool.ERASER))
            h.event(1020,ACTION_MOVE,false,400f to 305f)
            h.event(1030,ACTION_UP,false,400f to 270f)
            assertTrue(frames.queue.isEmpty())
            assertEquals(last,pane.viewport)
            assertNull(h.caption())
            model.setTools(pane.tools.copy(tool=Tool.INK))
            h.flick(1500)
            assertEquals(1,frames.queue.size)
        }
    }

    @Test fun aDoubleTapOnInkIsNotTwoBlankPaperTaps() {
        open().use { h ->
            val fit = pane.viewport
            val p = Vec2(300f,420f)
            h.tap(1000,p,true)
            assertEquals(1,pane.scene.elements.size)
            h.tap(1700,p)
            h.tap(1830,p)
            repeat(16) { h.frame() }
            assertEquals(fit,pane.viewport)
            val blank = p+Vec2(80f,10f)
            h.tap(2300,blank)
            h.tap(2430,blank)
            repeat(16) { h.frame() }
            assertEquals(2.2f,pane.viewport.scale/fit.scale,.001f)
        }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun pageCountStaysOutsideTheZoomTargetAndItsHandlesWinTheirHitTest() {
        val host = View(app)
        val dp = host.resources.displayMetrics.density
        host.layout(0,0,(360*dp).toInt(),(780*dp).toInt())
        val bar = FastScroller(host)
        val boxes = mutableListOf<Bounds>()
        val target = object : Canvas() {
            override fun drawRoundRect(left: Float,top: Float,right: Float,bottom: Float,
                                       rx: Float,ry: Float,paint: Paint) {
                boxes += Bounds(left,top,right,bottom)
            }
        }
        bar.show()
        val nearLabel = Bounds(190*dp,68*dp,294*dp,123*dp)
        bar.draw(target,0,120,null)
        assertTrue(boxes.first().intersects(nearLabel))
        boxes.clear()
        bar.draw(target,0,120,nearLabel)
        assertEquals(5,boxes.size)
        assertTrue(boxes.none { it.intersects(nearLabel) })
        val thumb = Vec2(342*dp,94*dp)
        // 300 + 16 dp reaches the left edge of the 44 dp touch strip.
        for (right in listOf(300*dp,thumb.x)) {
            val overlap = Bounds(200*dp,40*dp,right,thumb.y)
            boxes.clear()
            bar.draw(target,0,120,overlap)
            assertTrue(boxes.isEmpty())
            assertFalse(bar.take(thumb,0,120,overlap))
        }
        assertTrue(bar.take(thumb,0,120,nearLabel))
        assertEquals(119,bar.drag(host.height.toFloat()))
        bar.hide()
        assertFalse(bar.dragging)
    }
}
