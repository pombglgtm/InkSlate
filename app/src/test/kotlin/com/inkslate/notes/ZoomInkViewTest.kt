package com.inkslate.notes

import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent.*
import android.view.SurfaceView
import android.view.ViewConfiguration
import androidx.core.view.children
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.inkslate.canvas.*
import com.inkslate.pdf.PdfQuality
import com.inkslate.pdf.PdfNight
import com.inkslate.storage.*
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33],application=InkApplication::class,shadows=[SoftwarePdf::class,SoftwarePage::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ZoomInkViewTest {
    private val app get() = RuntimeEnvironment.getApplication() as InkApplication
    private val store = ViewModelStore()
    private val model by lazy {
        ViewModelProvider(store,ViewModelProvider.AndroidViewModelFactory(app))[NotebookModel::class.java]
    }
    private val pane get() = model.active!!
    private val zoom get() = model.rich!!.zoom
    private fun await(condition: () -> Boolean) {
        val limit = System.nanoTime()+TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.nanoTime()>limit) fail("timeout ${model.notice}")
            Thread.yield()
        }
    }
    @After fun close() { store.clear(); app.library.close() }

    private fun views(type: String,verify: (InkViewHarness,InkViewHarness) -> Unit) {
        if (type == PDF_DOCUMENT) {
            shadowOf(app.getSystemService(android.app.ActivityManager::class.java)!!).setMemoryClass(512)
            val doc = DocumentEntity("doc",null,"PDF","PDF",600f,800f,"BLANK",PDF_DOCUMENT)
            val folder = app.filesDir.resolve("documents/doc").also { it.mkdirs() }
            PDDocument().use {
                it.addPage(PDPage(PDRectangle(600f,800f)))
                it.save(folder.resolve("source.pdf"))
            }
            runBlocking(Dispatchers.IO) {
                app.library.dao().importPdf(doc,listOf(PageEntity("p",doc.id,0,600f,800f,"BLANK",0)))
            }
            model.open(doc)
        } else model.create("Zoom",PaperSize.A4,600f,800f,PageTemplate.BLANK,type == INFINITE_CANVAS)
        await { !model.busy && model.active!=null }
        model.toggleZoom()
        InkViewHarness(model).use { upper ->
            upper.resize(900,670)
            InkViewHarness(model,dock=true,lifecycle=upper.lifecycle).use { dock ->
                dock.resize(900,270)
                upper.current.present()
                dock.current.present()
                upper.advance()
                verify(upper,dock)
            }
        }
    }

    @Test fun rotatingReaderAndDockRequireTheirOwnNewFrameToUncover() = views(PDF_DOCUMENT) { upper,dock ->
        val oldUpper = upper.current
        val oldDock = dock.current
        upper.resize(670,900,0)
        dock.resize(670,340,0)
        assertTrue(oldUpper.coveredAtRelease && oldDock.coveredAtRelease)
        assertNotSame(oldUpper,upper.current)
        assertNotSame(oldDock,dock.current)
        oldUpper.present()
        oldDock.present()
        upper.advance(0)
        assertTrue(upper.view.veil.isShown && dock.view.veil.isShown)
        upper.current.present()
        upper.advance(0)
        assertFalse(upper.view.veil.isShown)
        assertTrue(dock.view.veil.isShown)
        dock.current.present()
        upper.advance(0)
        assertFalse(dock.view.veil.isShown)
    }

    private fun checkWriting(upper: InkViewHarness,dock: InkViewHarness) {
        val top = pane.viewport
        val target = zoom.box!!
        val transform = target.transform(top,Vec2(900f,270f))
        assertEquals(transform,dock.current.painter.frame.sheets.single().transform)
        assertSame(pane,dock.current.painter.frame.sheets.single().pane)
        assertSame(pane,upper.current.painter.frame.sheets.single().pane)
        dock.event(1000,ACTION_DOWN,true,450f to 135f)
        dock.event(1010,ACTION_MOVE,true,510f to 165f)
        assertTrue(pane.scene.elements.isEmpty())
        assertTrue(dock.current.previews.last().preview is Preview.Trace)
        val live = upper.current.previews.last()
        assertSame(dock.current.previews.last().preview,live.preview)
        assertEquals(top,live.transform)
        assertNotNull(upper.current.painter.front.plan(live))
        // A palm arriving on the other surface cannot move the camera.
        upper.pinch(1030)
        assertEquals(top,pane.viewport)
        dock.event(1110,ACTION_UP,true,540f to 165f)
        assertEquals(top,pane.viewport)
        val stroke = pane.scene.elements.single() as StrokeElement
        assertEquals(3,stroke.points.size)
        assertTrue((stroke.points.first().pos-target.center).length() < .001f)
        assertTrue((stroke.points.last().pos-transform.world(Vec2(540f,165f))).length() < .001f)
        assertEquals(FlushResult.SAVED,model.flushBlocking(5000))
        assertEquals(pane.scene,runBlocking { app.store.read(pane.documentId,pane.pageId).scene })
        model.setTools(PenBox(tool=Tool.ERASER))
        dock.view.update(model.revision,false)
        dock.event(1700,ACTION_DOWN,true,450f to 135f)
        dock.event(1710,ACTION_UP,true,450f to 135f)
        assertTrue(pane.scene.elements.isEmpty())
        model.edit { undo() }
        assertEquals(stroke,pane.scene.elements.single())
        model.edit { undo() }
        assertFalse(pane.history.canUndo)
    }

    @Test fun pagedZoomCommitsExactlyOnceAndSharesAnEraser() = views(PAGED_NOTEBOOK,::checkWriting)
    @Test fun zoomObjectHandoffUsesEachViewsTicketAndDirectToolChangesCancelBoth() = views(PAGED_NOTEBOOK) { upper,dock ->
        val center = zoom.box!!.center
        val item = TextElement("txt",Bounds(center.x-90,center.y-50,center.x,center.y),Color.BLACK,1,"text")
        pane.add(item)
        model.selectElement(pane,item.id)
        val views = listOf(upper,dock)
        views.forEach { it.view.update(model.revision,false) }
        repeat(3) { upper.advance(); views.forEach { it.current.present() } }
        upper.advance()
        fun drag(t: Long) {
            val handle = pane.selectedBox()!!.handles()[2]
            val p = dock.current.painter.frame.sheets.single().transform.screen(handle)
            dock.event(t,ACTION_DOWN,true,p.x to p.y)
            dock.event(t+20,ACTION_MOVE,true,p.x+28 to p.y+22)
            assertTrue(dock.view.overlay.preview is Preview.Object)
            assertSame(dock.view.overlay.preview,upper.view.overlay.preview)
            dock.event(t+40,ACTION_UP,true,p.x+40 to p.y+27)
            assertTrue(views.all { it.view.overlay.waiting && it.current.previews.isEmpty() })
        }
        drag(1000)
        upper.current.present()
        upper.advance()
        assertNull(upper.view.overlay.preview)
        assertTrue(dock.view.overlay.waiting)
        val old = dock.current.tickets.last()
        drag(2000)
        dock.current.painter.presented(old)
        upper.advance()
        assertTrue(views.all { it.view.overlay.waiting })
        model.setTools(PenBox())
        views.forEach { it.view.update(model.revision,false) }
        assertTrue(views.all { it.view.overlay.preview == null })
        views.forEach { it.current.present() }
        upper.advance()
        assertTrue(views.all { it.view.overlay.preview == null })
    }
    @Test fun boardZoomAlsoAllowsNegativeCoordinates() = views(INFINITE_CANVAS,::checkWriting)
    @Test fun pdfZoomIncludesIndependentHighResolutionPatchesAndSharedInk() = views(PDF_DOCUMENT) { upper,dock ->
        val first = upper.current.painter.frame.sheets.single()
        val second = dock.current.painter.frame.sheets.single()
        assertSame(first.pdf,second.pdf)
        assertTrue(first.keys.any { !it.preview })
        assertTrue(second.keys.any { !it.preview && it !in first.keys })
        runBlocking { first.pdf!!.load(first.keys+second.keys) {} }
        assertTrue((first.keys+second.keys).all { first.pdf!!.peek(it)!=null })
        checkWriting(upper,dock)
    }

    @Test fun targetDragResizeAndStepsKeepTheSameWorldCenterInBothWindows() = views(INFINITE_CANVAS) { upper,dock ->
        val start = zoom.box!!
        val view = pane.viewport
        val center = view.screen(start.center)
        upper.event(1000,ACTION_DOWN,false,center.x to center.y)
        upper.event(1020,ACTION_MOVE,false,(center.x+80f) to (center.y-20f))
        upper.event(1040,ACTION_UP,false,(center.x+80f) to (center.y-20f))
        val shifted = zoom.box!!
        assertEquals(center.x+80f,view.screen(shifted.center).x,.1f)
        assertEquals(center.y-20f,view.screen(shifted.center).y,.1f)
        val corner = zoom.target!!.corners[2]
        upper.event(1300,ACTION_DOWN,false,corner.x to corner.y)
        upper.event(1320,ACTION_MOVE,false,(corner.x+32f) to (corner.y+8f))
        upper.event(1350,ACTION_UP,false,(corner.x+32f) to (corner.y+8f))
        assertTrue(zoom.box!!.factor<shifted.factor)
        val margin = zoom.box!!.marginX
        for (step in listOf(1,1,-1,1,0)) {
            model.stepZoom(step)
            upper.view.update(model.revision,false)
            dock.view.update(model.revision,false)
            val active = dock.current.painter.frame.sheets.single().transform
            assertTrue((active.world(Vec2(450f,135f))-zoom.box!!.center).length()<.001f)
            assertTrue(zoom.target!!.corners.all { it in Bounds(0f,0f,900f,670f) })
        }
        assertEquals(margin,zoom.box!!.center.x,.001f)
        assertTrue(zoom.box!!.center.y > shifted.center.y)
        assertFalse(pane.history.canUndo)
    }

    @Test fun stopAndResizeFlushLowerRealSamplesOnceAndRejectLatePresents() = views(PAGED_NOTEBOOK) { upper,dock ->
        dock.event(3000,ACTION_DOWN,true,200f to 140f)
        dock.event(3020,ACTION_MOVE,true,300f to 140f)
        val retired = dock.current
        var barriers = 0
        upper.lifecycle.stop { barriers++; assertEquals(FlushResult.SAVED,model.flushBlocking(5000)) }
        assertEquals(1,barriers)
        repeat(4) { n ->
            dock.resize(880-n*20,270+n*10)
            upper.resize(880-n*20,670-n*10)
            upper.current.present()
            dock.current.present()
            upper.advance()
        }
        assertTrue(retired.released)
        retired.present()
        // Changing the upper size also posts a new dock camera after its own
        // size transaction. Present that last live frame before waiting for stale timeouts.
        val live = listOf(upper.current,dock.current)
        val tickets = live.map { it.tickets.size }
        live.forEach { it.present() }
        upper.advance(3200)
        assertEquals(tickets,live.map { it.tickets.size })
        assertEquals(live,listOf(upper.current,dock.current))
        assertEquals(2,(pane.scene.elements.single() as StrokeElement).points.size)
        assertEquals(pane.scene,runBlocking { app.store.read(pane.documentId,pane.pageId).scene })
        assertNull(model.notice)
        dock.stroke(5000)
        assertEquals(2,pane.scene.elements.size)
    }

    private fun checkMirroredPaint(upper: InkViewHarness,dock: InkViewHarness,dimPdf: Boolean) {
        model.dark = true
        model.settings.changeStraighten(false) // Explicitly verify freehand front-buffer paint.
        for ((i,brush) in listOf(BrushType.HIGHLIGHTER,BrushType.BALLPOINT,BrushType.DASHED).withIndex()) {
            model.setTools(PenBox(preset=Preset(brush,Color.BLACK,8f)))
            listOf(upper,dock).forEach { it.view.update(model.revision,true) }
            val time = 1000L+i*1000
            dock.event(time,ACTION_DOWN,true,310f to 130f)
            dock.event(time+20,ACTION_MOVE,true,440f to 130f)
            assertEquals(i,pane.scene.elements.size)
            val packets = listOf(dock,upper).map { it.current.previews.last() }
            assertSame(packets[0].preview,packets[1].preview)
            for ((view,packet) in listOf(dock,upper).zip(packets)) {
                val paints = mutableListOf<Paint>()
                val target = object : Canvas() {
                    // This records paint commands. Legacy Canvas has an empty device clip.
                    override fun clipRect(left: Float,top: Float,right: Float,bottom: Float) = true
                    override fun drawPath(path: Path,paint: Paint) { paints.add(Paint(paint)) }
                }
                view.current.painter.onDrawFrontBufferedLayer(target,900,670,packet)
                val paint = paints.single()
                assertEquals(if (dimPdf) 0 else 148,Color.red(paint.color))
                assertEquals(if (brush == BrushType.HIGHLIGHTER) Paint.Cap.BUTT else Paint.Cap.ROUND,paint.strokeCap)
                assertEquals(if (brush == BrushType.HIGHLIGHTER) 97 else 255,paint.alpha)
                assertEquals(brush == BrushType.DASHED,paint.pathEffect!=null)
            }
            dock.event(time+35,ACTION_UP,true,460f to 130f)
            assertEquals(i+1,pane.scene.elements.size)
            assertEquals(Color.BLACK,(pane.scene.elements.last() as StrokeElement).colorArgb)
        }
    }

    @Test fun tapeIsWindowBufferedInBothViewsAndTapCancellationNeverLeavesInk() = views(PAGED_NOTEBOOK) { upper,dock ->
        val views = listOf(upper,dock)
        model.setTools(PenBox(tool=Tool.TAPE))
        val preset = TapePreset(18f,0xffa094dc.toInt(),TapeStyle.STRIPED)
        model.settings.changeTape(preset)
        views.forEach { it.view.update(model.revision,false) }
        val tickets = views.map { it.current.tickets.last() }
        dock.event(1000,ACTION_DOWN,true,160f to 135f)
        dock.event(1030,ACTION_MOVE,true,440f to 170f)
        dock.event(1050,ACTION_MOVE,true,740f to 142f)
        val preview = dock.view.overlay.preview as Preview.Strip
        assertSame(preview,upper.view.overlay.preview)
        assertTrue(pane.scene.elements.isEmpty())
        assertFalse(pane.history.canUndo)
        dock.event(1070,ACTION_UP,true,740f to 142f)
        val tape = pane.scene.tapes.single()
        assertEquals(preview.element,tape)
        assertEquals(preset.style,tape.style)
        assertEquals(preset.width,tape.height,.001f)
        assertEquals(0f,tape.rotation,0f)
        assertTrue(views.all { it.view.overlay.waiting && it.current.previews.isEmpty() })
        views.forEachIndexed { i,v -> v.current.painter.presented(tickets[i]) }
        upper.advance()
        assertTrue(views.all { it.view.overlay.waiting })
        upper.current.present()
        upper.advance()
        assertNull(upper.view.overlay.preview)
        assertTrue(dock.view.overlay.waiting)
        dock.current.present()
        upper.advance()
        assertNull(dock.view.overlay.preview)
        dock.event(1250,ACTION_DOWN,true,450f to 135f)
        dock.event(1270,ACTION_UP,true,450f to 135f)
        val open = tape.copy(revealed=true)
        assertEquals(listOf(open),pane.scene.elements)
        model.setTools(PenBox())
        views.forEach { it.view.update(model.revision,false) }
        for (end in listOf(ACTION_CANCEL,ACTION_UP,-1)) {
            dock.event(1800,ACTION_DOWN,true,450f to 135f)
            if (end==-1) upper.lifecycle.finishInput()
            else dock.view.sendPointer(1820,end,true,450f to 135f,flags=FLAG_CANCELED)
            assertEquals(listOf(open),pane.scene.elements)
        }
        dock.event(2000,ACTION_DOWN,true,450f to 135f)
        dock.event(2010,ACTION_MOVE,true,451f to 135f)
        dock.event(2020,ACTION_UP,true,451f to 135f)
        assertEquals(listOf(tape),pane.scene.elements)
        assertTrue(views.all { it.current.previews.isEmpty() })
        for (eraser in listOf(true,false)) for (action in listOf(ACTION_DOWN,ACTION_UP))
            dock.view.sendPointer(2600,action,true,450f to 135f,eraser=eraser,
                buttons=if (eraser) 0 else BUTTON_STYLUS_PRIMARY)
        assertEquals(listOf(tape),pane.scene.elements)
        model.setTools(PenBox(tool=Tool.TAPE))
        dock.event(3100,ACTION_DOWN,true,100f to 40f)
        dock.event(3110,ACTION_MOVE,true,700f to 40f)
        assertTrue(views.all { it.view.overlay.preview is Preview.Strip })
        dock.event(3120,ACTION_CANCEL,true,700f to 40f)
        assertTrue(views.all { it.view.overlay.preview==null && it.current.previews.isEmpty() })
        assertEquals(listOf(tape),pane.scene.elements)
        assertEquals(FlushResult.SAVED,model.flushBlocking(5000))
        assertEquals(pane.scene,runBlocking { app.store.read(pane.documentId,pane.pageId).scene })
    }

    @Test fun fastTapBeforePresentationRemovesTheObsoleteMaskFromBothWindows() = views(PAGED_NOTEBOOK) { upper,dock ->
        model.setTools(PenBox(tool=Tool.TAPE))
        val both = listOf(upper,dock)
        both.forEach { it.view.update(model.revision,false) }
        dock.event(1000,ACTION_DOWN,true,250f to 135f)
        dock.event(1020,ACTION_MOVE,true,600f to 135f)
        dock.event(1040,ACTION_UP,true,640f to 135f)
        assertTrue(both.all { it.view.overlay.waiting })
        val old = both.map { it.current.tickets.last() }
        dock.event(1100,ACTION_DOWN,true,450f to 135f)
        dock.event(1120,ACTION_UP,true,450f to 135f)
        assertTrue(pane.scene.tapes.single().revealed)
        assertTrue(both.all { it.view.overlay.preview==null })
        dock.event(1200,ACTION_DOWN,true,250f to 210f)
        dock.event(1220,ACTION_MOVE,true,590f to 210f)
        both.forEachIndexed { i,h -> h.current.painter.presented(old[i]) }
        dock.advance()
        assertTrue(both.all { it.view.overlay.movingNow && it.current.previews.isEmpty() })
        dock.event(1240,ACTION_CANCEL,true,590f to 210f)
        assertTrue(pane.scene.tapes.single().revealed)
    }

    @Test fun temporaryBrushOwnsStraighteningAndScribbleEvenWhenTheSelectedToolIsTape() =
        views(PAGED_NOTEBOOK) { upper,dock ->
            val marker = Preset(BrushType.HIGHLIGHTER,0xff93d733.toInt(),15f,.65f)
            model.settings.changeSide(SideAction.PREVIOUS)
            model.settings.changeStabilizer(2)
            model.setTools(PenBox(preset=marker))
            model.setTools(PenBox(tool=Tool.TAPE))
            val both = listOf(upper,dock)
            fun sweep(t: Long) {
                both.forEach { it.view.update(model.revision,false) }
                fun send(ms: Int,action: Int,x: Float) =
                    dock.view.sendPointer(t+ms,action,true,x to 135f,buttons=BUTTON_STYLUS_PRIMARY)
                send(0,ACTION_DOWN,310f)
                for (n in 1..4) send(50*n,ACTION_MOVE,if (n%2==0) 310f else 590f)
                send(230,ACTION_UP,365f)
            }
            assertEquals(marker,model.previousBrush)
            sweep(1000)
            val line = pane.scene.elements.single() as StrokeElement
            assertEquals(BrushType.HIGHLIGHTER,line.brushType)
            assertEquals(marker.markerOpacity,line.alpha,0f)
            assertEquals(2,line.points.size)
            assertEquals(Tool.TAPE,pane.tools.tool)
            assertTrue(both.all { it.current.previews.isEmpty() && it.view.overlay.waiting })
            both.forEach { it.current.present() }
            dock.advance()
            model.setTools(PenBox(preset=marker))
            assertEquals(BrushType.FOUNTAIN_PEN,model.previousBrush.brush)
            sweep(1600)
            assertTrue(pane.scene.elements.isEmpty())
            assertEquals(marker,pane.tools.preset)
            assertTrue(both.all { it.current.previews.last().preview is Preview.Trace })
            model.edit { undo() }
            assertEquals(listOf(line),pane.scene.elements)
        }

    @Test fun rawDockScrubDiscardsBothFrontTracesButStopWithoutUpOnlySavesInk() = views(PAGED_NOTEBOOK) { upper,dock ->
        model.settings.changeStabilizer(2)
        val center = zoom.box!!.center
        val target = ShapeElement("old",Bounds(center.x-4,center.y-28,center.x+4,center.y+28),Color.BLACK,0)
        pane.add(target)
        model.refresh()
        val both = listOf(upper,dock)
        both.forEach { it.view.update(model.revision,false) }
        val initial = both.map { it.current.cancels }
        fun scrub(t: Long) {
            dock.event(t,ACTION_DOWN,true,330f to 135f)
            for (i in 1..4) dock.event(t+65*i,ACTION_MOVE,true,
                (if (i%2==1) 570f else 330f) to (135f+i))
            assertEquals(listOf(target),pane.scene.elements)
            assertTrue(both.all { it.current.previews.last().preview is Preview.Trace })
        }
        scrub(1000L)
        dock.event(1280,ACTION_UP,true,330f to 139f)
        val release = SystemClock.uptimeMillis()
        assertTrue(pane.scene.elements.isEmpty())
        both.forEachIndexed { i,v ->
            assertEquals(initial[i]+1,v.current.cancels)
            assertNull(v.view.overlay.preview)
        }
        fun flash(h: InkViewHarness): Int? {
            var alpha: Int? = null
            val canvas = object : Canvas() {
                override fun drawCircle(cx: Float, cy: Float, radius: Float, paint: Paint) {
                    if (paint.color and 0xffffff==0x08766e) alpha=paint.alpha
                }
            }
            h.view.children.filter { it !is SurfaceView }.forEach { it.draw(canvas) }
            return alpha
        }
        fun checkFade() = both.forEach {
            // Drawing the first view can also advance the other window's VSync.
            val elapsed = SystemClock.uptimeMillis()-release
            assertEquals((165*(1f-elapsed/220f)).toInt(),flash(it))
        }
        checkFade()
        dock.advance(110)
        checkFade()
        dock.advance(111)
        assertTrue(both.all { flash(it)==null })
        assertEquals(FlushResult.SAVED,model.flushBlocking(5000))
        assertEquals(pane.scene,runBlocking { app.store.read(pane.documentId,pane.pageId).scene })
        model.edit { undo() }
        assertEquals(listOf(target),pane.scene.elements)
        scrub(2000L)
        upper.lifecycle.finishInput()
        assertEquals(target,pane.scene.elements.first())
        assertTrue(pane.scene.elements.last() is StrokeElement)
        assertEquals(2,pane.scene.elements.size)
    }

    @Test fun straightAndHeldMarkersMirrorWithoutAppendingOrLosingHighlighterSemantics() = views(PAGED_NOTEBOOK) { upper,dock ->
        assertTrue(model.settings.highlighterStraighten)
        model.setTools(PenBox(preset=Preset(BrushType.HIGHLIGHTER,Color.YELLOW,15f,.65f)))
        val views = listOf(upper,dock)
        views.forEach { it.view.update(model.revision,false) }
        for (automatic in listOf(true,false)) {
            if (!automatic) model.settings.changeStraighten(false)
            val start = if (automatic) 1000L else 2200L
            dock.event(start,ACTION_DOWN,true,250f to 110f)
            dock.event(start+20,ACTION_MOVE,true,370f to 170f)
            dock.event(start+40,ACTION_MOVE,true,610f to 118f)
            if (automatic) assertTrue(views.all { it.current.previews.isEmpty() })
            else {
                dock.advance(399)
                assertTrue(views.all { it.current.previews.last().preview is Preview.Trace && it.view.overlay.preview==null })
                dock.advance(1)
            }
            val live = dock.view.overlay.preview as Preview.Strip
            assertSame(live,upper.view.overlay.preview)
            val line = live.element as StrokeElement
            assertEquals(2,line.points.size)
            assertEquals(line.points.first().y,line.points.last().y,0f)
            views.forEach { it.view.overlay.draw(Canvas()) }
            dock.advance()
            if (!automatic) assertTrue(views.all { it.current.cancels==1 })
            val previous = views.map { it.current.tickets.last() }
            dock.event(start+500,ACTION_UP,true,620f to 117f)
            val stroke = pane.scene.elements.last() as StrokeElement
            assertEquals(BrushType.HIGHLIGHTER,stroke.brushType)
            assertTrue(stroke.underlay)
            assertEquals(.65f,stroke.alpha,0f)
            assertEquals(2,stroke.points.size)
            assertTrue(views.all { it.view.overlay.waiting })
            views.forEachIndexed { i,h -> h.current.painter.presented(previous[i]) }
            dock.advance()
            assertTrue(views.all { it.view.overlay.waiting })
            views.forEachIndexed { i,h -> assertTrue(h.current.tickets.last()>previous[i]) }
            upper.current.present()
            dock.advance()
            assertNull(upper.view.overlay.preview)
            assertTrue(dock.view.overlay.waiting)
            dock.current.present()
            dock.advance()
            assertTrue(views.all { it.view.overlay.preview==null })
        }
        assertEquals(2,pane.scene.elements.size)
        pane.erase(listOf((pane.scene.elements.first() as StrokeElement).points.first().pos),
            5f,EraseMode.STROKE,highlighterOnly=true)
        assertTrue(pane.scene.elements.isEmpty())
    }

    @Test fun darkPaperMirrorUsesTheSameLiveColorOpacityCapsAndDashes() = views(PAGED_NOTEBOOK) { upper,dock ->
        checkMirroredPaint(upper,dock,false)
    }

    @Test fun darkPdfMirrorLeavesBlackInkBlackBeforeUp() = views(PDF_DOCUMENT) { upper,dock ->
        model.settings.changePdfNight(PdfNight.DIM)
        checkMirroredPaint(upper,dock,true)
    }

    @Test fun smartPdfMirrorLiftsInkOnBothSurfacesWithoutChangingTheSavedStroke() = views(PDF_DOCUMENT) { upper,dock ->
        assertEquals(PdfNight.SMART,model.settings.pdfNight)
        checkMirroredPaint(upper,dock,false)
    }

    @Test fun longMirroredStrokesReuseBatchesAndThePeerNeverOwnsTheEdit() = views(INFINITE_CANVAS) { upper,dock ->
        model.settings.changeHold(false)
        model.setTools(PenBox(preset=Preset(BrushType.BALLPOINT,Color.BLACK,3f)))
        dock.event(1000,ACTION_DOWN,true,50f to 135f)
        var largest = 0
        repeat(160) { n ->
            dock.event(1010L+n,ACTION_MOVE,true,(54f+4*n) to 135f)
            val peer = upper.current.previews.last()
            val owner = dock.current.previews.last()
            assertSame(owner.preview,peer.preview)
            assertNotEquals(owner.transform,peer.transform)
            val batch = (peer.preview as Preview.Trace).batch
            assertEquals(1,batch.points.size)
            val plan = upper.current.painter.front.plan(peer)!!
            largest = maxOf(largest,plan.parts.sumOf { it.samples.size })
        }
        assertTrue("opaque mirror must only rebuild its dirty tail, saw $largest samples",largest < 130)
        val stale = upper.current.previews.last()
        dock.event(1250,ACTION_CANCEL,true,690f to 135f)
        assertNull(upper.current.painter.front.plan(stale))
        assertFalse(pane.history.canUndo)
        assertTrue(pane.scene.elements.isEmpty())
        upper.event(1800,ACTION_DOWN,true,450f to 335f)
        upper.event(1810,ACTION_MOVE,true,455f to 338f)
        assertSame(upper.current.previews.last().preview,dock.current.previews.last().preview)
        assertTrue(pane.scene.elements.isEmpty())
        upper.event(1820,ACTION_UP,true,460f to 340f)
        assertEquals(1,pane.scene.elements.size)
        model.edit { undo() }
        assertFalse(pane.history.canUndo)
        assertTrue(pane.scene.elements.isEmpty())
    }

    @Test fun qualityChangeWithCameraMotionCannotRetireTheOtherWindowsNewPlan() = views(PDF_DOCUMENT) { upper,dock ->
        val pdf = model.pdf!!.tiles
        for ((n,quality) in listOf(PdfQuality.ULTRA,PdfQuality.STANDARD,PdfQuality.HIGH).withIndex()) {
            val old = upper.current.painter.frame.sheets.single().keys.filterNot { it.preview }
            model.settings.changeQuality(quality)
            model.stepZoom(if (n%2==0) 1 else -1)
            // The upper view synchronizes the dock's camera before Compose updates its settings.
            upper.view.update(model.revision,false)
            dock.view.update(model.revision,false)
            val latest = listOf(upper,dock).map { it.current.painter.frame.sheets.single().keys }
            val patches = latest.map { it.filterNot { it.preview } }
            assertTrue(patches.all { it.isNotEmpty() })
            listOf(upper,dock).forEach { it.current.painter.frame.sheets.single().checkSampleDensity(quality) }
            assertEquals(1,patches.flatten().map { it.generation }.distinct().size)
            // P1 releases its queue priority on the view dispatcher. Pump that
            // dispatcher while the explicit two-window load waits for its turn.
            runBlocking {
                val loaded = async(Dispatchers.IO) { pdf.load(latest.flatten()) {} }
                await { loaded.isCompleted }
                loaded.await()
            }
            assertTrue(latest.flatten().all { pdf.peek(it)!=null })
            assertTrue(old.none { pdf.drawable(it)!=null })
        }
    }

    @Test fun enteringImmersiveWithDockInputCommitsOnceAndLeavesNoStrandedMirror() = views(INFINITE_CANVAS) { upper,dock ->
        dock.event(2000,ACTION_DOWN,true,410f to 130f)
        dock.event(2030,ACTION_MOVE,true,490f to 140f)
        val retired = upper.current
        val old = retired.previews.last()
        upper.lifecycle.finishInput()
        model.immersive = true
        model.refresh()
        assertNull(retired.painter.front.plan(old))
        dock.surfaceChanged(0,0)
        upper.resize(980,1030)
        assertTrue(retired.released)
        assertEquals(2,(pane.scene.elements.single() as StrokeElement).points.size)
        val first = upper.current
        first.present()
        retired.present()
        upper.advance(3100)
        assertSame(first,upper.current)
        model.immersive = false
        model.refresh()
        upper.resize(900,670)
        dock.surfaceChanged(900,270)
        dock.view.update(model.revision,false)
        upper.current.present()
        dock.current.present()
        upper.advance()
        dock.stroke(6400)
        assertEquals(2,pane.scene.elements.size)
        assertEquals(FlushResult.SAVED,model.flushBlocking(5000))
        assertEquals(pane.scene,runBlocking { app.store.read(pane.documentId,pane.pageId).scene })
    }

    @Test fun aPenThatMovesToAnotherWindowWithoutHoverExitRetainsCooldownButCannotStrandTouch() =
        views(INFINITE_CANVAS) { upper,dock ->
            val old = pane.viewport
            upper.event(1000,ACTION_HOVER_ENTER,true,20f to 120f)
            upper.pinch(1500)
            assertEquals(old,pane.viewport)
            dock.stroke(2200)
            upper.pinch(2400)
            assertEquals(old,pane.viewport)
            upper.pinch(3000)
            assertNotEquals(old,pane.viewport)
            assertEquals(1,pane.scene.elements.size)
            model.settings.changeHover(true)
            upper.view.update(model.revision,false)
            dock.view.update(model.revision,false)
            dock.event(4000,ACTION_HOVER_ENTER,true,45f to 71f)
            assertTrue(dock.view.rings().any { it.x==45f && it.y==71f })
            upper.event(4020,ACTION_HOVER_MOVE,true,120f to 83f)
            assertTrue(dock.view.rings().isEmpty())
            assertTrue(upper.view.rings().any { it.x==120f && it.y==83f })
        }

    @Test fun aLaserInTheDockAppearsInBothViewsAndFadesWithoutInkTransactions() = views(INFINITE_CANVAS) { upper,dock ->
        fun laserPaths(h: InkViewHarness): Int {
            var count = 0
            val g = object : Canvas() {
                override fun drawPath(path: Path,paint: Paint) { count++ }
            }
            h.view.children.filterNot { it is SurfaceView }.forEach { it.draw(g) }
            return count
        }
        model.setTools(PenBox(preset=Preset(BrushType.LASER,Color.RED,3f)))
        dock.event(1000,ACTION_DOWN,true,450f to 130f)
        dock.event(1040,ACTION_MOVE,true,510f to 135f)
        for (h in listOf(upper,dock)) assertEquals(4,laserPaths(h))
        dock.event(1060,ACTION_UP,true,530f to 135f)
        upper.advance(2450)
        for (h in listOf(upper,dock)) {
            assertEquals(0,laserPaths(h))
            assertTrue(h.current.previews.isEmpty())
        }
        assertFalse(pane.history.canUndo)
        assertTrue(pane.scene.elements.isEmpty())
    }

    // Ignore the two filled circles of the Zoom target grip.
    private fun InkView.outlines() = rings().filter { it.style == Paint.Style.STROKE }

    private fun InkView.assertEraserRing(radius: Float,at: Vec2? = null) {
        val visible = outlines()
        assertEquals("one eraser outline at radius $radius",1,visible.size)
        val ring = visible.single()
        assertNotEquals("the eraser range is not the optional pen dot",0xff3689ef.toInt(),ring.color)
        assertEquals(255,Color.alpha(ring.color))
        assertEquals(radius,ring.radius,.001f)
        if (at != null) {
            assertEquals(at.x,ring.x,.001f)
            assertEquals(at.y,ring.y,.001f)
        }
    }

    @Test fun sideAndTipEraseWithExactlyTheDisplayedRadiusOnBothCamerasEvenWithHoverOff() =
        views(PAGED_NOTEBOOK) { upper,dock ->
            val center = zoom.box!!.center
            val upperScale = pane.viewport.scale
            val dockScale = dock.current.painter.frame.sheets.single().transform.scale
            assertTrue(dockScale > upperScale)
            val cameras = listOf(upper to upperScale,dock to dockScale)
            fun update() = cameras.forEach { it.first.view.update(model.revision,model.dark) }
            fun rings(radius: Float) {
                for ((camera,scale) in cameras) camera.view.assertEraserRing(radius*scale)
            }
            fun line(id: String,brush: BrushType,dy: Float) = StrokeElement(id,brush,Color.BLACK,2f,.5f,
                listOf(-70f,70f).map { StrokePoint(center.x+it,center.y+dy,.5f,0f,0f,0L) },1)
            val ink = line("black",BrushType.BALLPOINT,0f)
            val inside = line("inside",BrushType.HIGHLIGHTER,15f)
            val outside = line("outside",BrushType.HIGHLIGHTER,19f)
            listOf(ink,inside,outside).forEach(pane::add)
            model.setTools(pane.tools.copy(eraserRadius=16f,highlighterOnly=true))
            update()
            fun side(t: Long,action: Int) =
                dock.view.sendPointer(t,action,true,450f to 135f,buttons=BUTTON_STYLUS_PRIMARY)
            assertFalse(model.settings.showHover)
            side(1000,ACTION_HOVER_ENTER)
            dock.view.assertEraserRing(16f*dockScale,Vec2(450f,135f))
            model.settings.changeHover(true)
            update()
            side(1020,ACTION_HOVER_MOVE)
            dock.view.assertEraserRing(16f*dockScale)
            model.settings.changeHover(false)
            update()
            dock.view.assertEraserRing(16f*dockScale)
            side(1060,ACTION_BUTTON_PRESS)
            side(1100,ACTION_DOWN)
            rings(16f)
            side(1120,ACTION_MOVE)
            rings(16f)
            side(1140,ACTION_UP)
            side(1150,ACTION_HOVER_ENTER)
            dock.view.assertEraserRing(16f*dockScale)
            dock.view.sendPointer(1160,ACTION_BUTTON_RELEASE,true,450f to 135f)
            assertEquals(Tool.INK,pane.tools.tool)
            assertTrue(dock.view.rings().isEmpty())
            assertSame(ink,pane.element("black"))
            assertSame(outside,pane.element("outside"))
            assertNull(pane.element("inside"))
            pane.undo()
            model.setTools(pane.tools.copy(eraser=EraseMode.PRECISION_SPLIT,eraserRadius=Eraser.LARGE))
            model.settings.changeHover(true)
            update()
            val p = pane.viewport.screen(center)
            fun tip(t: Long,action: Int) = upper.view.sendPointer(t,action,true,p.x to p.y,eraser=true)
            tip(2000,ACTION_HOVER_ENTER)
            upper.view.assertEraserRing(Eraser.LARGE*upperScale,p)
            tip(2020,ACTION_DOWN)
            rings(Eraser.LARGE)
            tip(2040,ACTION_UP)
            assertEquals(4,pane.scene.elements.filterIsInstance<StrokeElement>().count { it.brushType == BrushType.HIGHLIGHTER })
            assertSame(ink,pane.element("black"))
            assertTrue(cameras.all { it.first.current.previews.isEmpty() })
        }

    @Test fun selectedPhysicalAndHeldEraserHoverFollowTheCameraIndependentlyOfThePenDot() =
        views(PAGED_NOTEBOOK) { upper,dock ->
            var time = 1000L
            for (enabled in listOf(false,true)) {
                model.settings.changeHover(enabled)
                for (camera in listOf(upper,dock)) {
                    val view = camera.view
                    val tr = camera.current.painter.frame.sheets.single().transform
                    val point = tr.screen(zoom.box!!.center)
                    fun update() = view.update(model.revision,model.dark)
                    fun send(action: Int,tip: Boolean = false,held: Boolean = false) {
                        time += 20
                        view.sendPointer(time,action,true,point.x to point.y,eraser=tip,
                            buttons=if (held) BUTTON_STYLUS_PRIMARY else 0)
                    }
                    fun pen() {
                        if (!enabled) assertTrue(view.outlines().isEmpty())
                        else assertEquals(Ring(point.x,point.y,3f*view.resources.displayMetrics.density,
                            0xff3689ef.toInt(),Paint.Style.STROKE),view.outlines().single())
                    }
                    for (mode in EraseMode.entries) {
                        model.setTools(pane.tools.copy(tool=Tool.ERASER,eraser=mode,eraserRadius=Eraser.SMALL))
                        update()
                        send(ACTION_HOVER_ENTER)
                        view.assertEraserRing(Eraser.SMALL*tr.scale,point)
                        model.setTools(pane.tools.copy(eraserRadius=18.5f))
                        update()
                        view.assertEraserRing(18.5f*tr.scale,point)
                        model.setTools(pane.tools.copy(tool=Tool.INK))
                        update()
                        pen()
                        send(ACTION_HOVER_MOVE,tip=true)
                        view.assertEraserRing(18.5f*tr.scale,point)
                        send(ACTION_HOVER_MOVE)
                        pen()
                        send(ACTION_HOVER_MOVE,held=true)
                        view.assertEraserRing(18.5f*tr.scale,point)
                        send(ACTION_HOVER_MOVE)
                        pen()
                        send(ACTION_HOVER_MOVE,held=true)
                        send(ACTION_BUTTON_RELEASE)
                        pen()
                        assertEquals(Tool.INK,pane.tools.tool)
                        send(ACTION_HOVER_MOVE,tip=true)
                        send(ACTION_HOVER_EXIT)
                        assertTrue(view.outlines().isEmpty())
                    }
                    send(ACTION_HOVER_ENTER,tip=true)
                    view.assertEraserRing(18.5f*tr.scale,point)
                    view.onWindowFocusChanged(false)
                    assertTrue(view.outlines().isEmpty())
                    view.onWindowFocusChanged(true)
                    assertTrue(view.outlines().isEmpty())
                }
            }
        }

    @Test fun aStationaryPenCanClickToLockOrUnlockErasingWithoutLosingPalmRejection() =
        views(INFINITE_CANVAS) { upper,dock ->
            val before = pane.viewport
            val radius = pane.tools.eraserRadius*before.scale
            fun send(t: Long,action: Int,held: Boolean = false) =
                upper.view.sendPointer(t,action,true,120f to 182f,
                    buttons=if (held) BUTTON_STYLUS_PRIMARY else 0)
            send(1000,ACTION_HOVER_ENTER)
            assertTrue(upper.view.outlines().isEmpty())
            model.settings.changeSide(SideAction.SELECT)
            send(1020,ACTION_HOVER_MOVE,true)
            assertTrue(upper.view.outlines().isEmpty())
            send(1040,ACTION_HOVER_MOVE)
            model.settings.changeSide(SideAction.ERASE)
            send(1100,ACTION_BUTTON_PRESS,true)
            upper.view.assertEraserRing(radius)
            send(1120,ACTION_BUTTON_RELEASE)
            assertEquals(Tool.ERASER,pane.tools.tool)
            upper.view.assertEraserRing(radius)
            upper.pinch(1600)
            assertEquals(before,pane.viewport)
            send(1700,ACTION_BUTTON_PRESS,true)
            send(1720,ACTION_BUTTON_RELEASE)
            assertEquals(Tool.INK,pane.tools.tool)
            assertTrue(upper.view.outlines().isEmpty())
            send(1800,ACTION_HOVER_MOVE,true)
            upper.view.assertEraserRing(radius)
            dock.event(1820,ACTION_HOVER_ENTER,true,450f to 135f)
            assertTrue(upper.view.outlines().isEmpty())
            dock.event(1900,ACTION_HOVER_EXIT,true,450f to 135f)
            upper.pinch(2249)
            assertEquals(before,pane.viewport)
            upper.pinch(2450)
            assertTrue(pane.viewport.scale > before.scale)
            // Releasing a long hover hold or a press abandoned on exit is not a lock click.
            val release = 3000L+ViewConfiguration.getLongPressTimeout()+1L
            send(2900,ACTION_HOVER_ENTER)
            send(3000,ACTION_BUTTON_PRESS,true)
            send(3020,ACTION_HOVER_MOVE,true)
            upper.view.assertEraserRing(pane.tools.eraserRadius*pane.viewport.scale)
            send(release,ACTION_BUTTON_RELEASE)
            assertEquals(Tool.INK,pane.tools.tool)
            assertTrue(upper.view.outlines().isEmpty())
            send(release+100,ACTION_BUTTON_PRESS,true)
            send(release+110,ACTION_HOVER_EXIT,true)
            send(release+120,ACTION_BUTTON_RELEASE)
            assertEquals(Tool.INK,pane.tools.tool)
            assertTrue(upper.view.outlines().isEmpty())
        }

    @Test fun tapedSelectionHandleWinsOverRevealAndSnapsInBothViews() =
        views(PAGED_NOTEBOOK) { upper,dock ->
            val c = zoom.box!!.center
            val tape = TapeElement("held",Bounds(c.x-35,c.y-9,c.x+35,c.y+9),-1,1)
            pane.add(tape)
            model.selectElement(pane,tape.id)
            val both = listOf(upper,dock)
            both.forEach { it.view.update(model.revision,false) }
            val tr = dock.current.painter.frame.sheets.single().transform
            val center = tr.screen(c)
            val radius = 9*tr.scale+TURN_GAP_DP*dock.view.resources.displayMetrics.density
            val start = center+Vec2(0f,-radius)
            val end = center+Vec2(0f,-radius).rotate(Math.toRadians(87.0).toFloat())
            dock.event(1000,ACTION_DOWN,true,start.x to start.y)
            dock.event(1030,ACTION_MOVE,true,end.x to end.y)
            assertTrue(both.all { (it.view.overlay.preview as Preview.Rotate).pose.degrees==90f })
            dock.event(1070,ACTION_UP,true,end.x to end.y)
            val result = pane.scene.tapes.single()
            assertEquals(90f,result.rotationDeg,.001f)
            assertFalse(result.revealed)
            assertTrue(both.all { it.view.overlay.waiting && it.current.previews.isEmpty() })
            model.edit { undo() }
            assertEquals(tape,pane.scene.tapes.single())
        }

    @Test fun mirroredTurnUsesEachWindowsOwnAcknowledgementAndFocusLossCancelsTheNextTurn() =
        views(PAGED_NOTEBOOK) { upper,dock ->
            val c = zoom.box!!.center
            val item = TextElement("caption",Bounds(c.x-36,c.y-14,c.x+36,c.y+14),
                Color.BLACK,1,"Text",fontSize=12f,alignment=TextAlignment.RIGHT,fill=NoteFill.SKY,border=true)
            pane.add(item)
            model.selectElement(pane,item.id)
            val cameras = listOf(upper,dock)
            cameras.forEach { it.view.update(model.revision,false) }
            repeat(3) { upper.advance(); cameras.forEach { it.current.present() } }
            upper.advance()
            val center = Vec2(450f,135f)
            val density = dock.view.resources.displayMetrics.density
            val r = 14f*dock.current.painter.frame.sheets.single().transform.scale+TURN_GAP_DP*density
            dock.event(1000,ACTION_DOWN,true,center.x to center.y-r)
            dock.event(1010,ACTION_MOVE,true,center.x+r to center.y)
            val turn = dock.view.overlay.preview as Preview.Rotate
            assertSame(turn,upper.view.overlay.preview)
            assertEquals(90f,turn.pose.degrees,0f)
            dock.event(1020,ACTION_UP,true,center.x+r to center.y)
            assertTrue(cameras.all { it.view.overlay.waiting && it.current.previews.isEmpty() })
            val rotated = pane.scene
            assertEquals(90f,pane.selectedBox()!!.rotationDeg,.001f)
            upper.current.present()
            upper.advance()
            assertNull(upper.view.overlay.preview)
            assertTrue(dock.view.overlay.waiting)
            val old = dock.current.tickets.last()
            dock.event(2000,ACTION_DOWN,true,center.x+r to center.y)
            dock.event(2010,ACTION_MOVE,true,center.x to center.y+r)
            dock.current.painter.presented(old)
            upper.advance()
            assertTrue(cameras.all { it.view.overlay.preview is Preview.Rotate && !it.view.overlay.waiting })
            dock.view.onWindowFocusChanged(false)
            assertSame(rotated,pane.scene)
            assertTrue(cameras.all { it.view.overlay.preview == null && it.current.previews.isEmpty() })
        }
}
