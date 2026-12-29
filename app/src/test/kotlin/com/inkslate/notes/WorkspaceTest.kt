package com.inkslate.notes

import android.os.Looper
import android.view.*
import android.view.MotionEvent.*
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.inkslate.canvas.*
import com.inkslate.pdf.*
import com.inkslate.storage.*
import com.tom_roush.pdfbox.pdmodel.*
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33],application=InkApplication::class,shadows=[SoftwarePdf::class,SoftwarePage::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class WorkspaceTest {
    private val app get() = RuntimeEnvironment.getApplication() as InkApplication
    private val store = ViewModelStore()
    private val home by lazy { ViewModelProvider(store,ViewModelProvider.AndroidViewModelFactory(app))[NotebookModel::class.java] }
    private val space by lazy { Workspace(home) }
    private val dao get() = app.library.dao()
    private val active get() = space.current!!
    private fun await(condition: () -> Boolean) {
        val limit = System.nanoTime()+TimeUnit.SECONDS.toNanos(12)
        while (!condition()) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.nanoTime()>limit) fail("timeout ${home.message} ${space.current?.message}")
            Thread.yield()
        }
    }
    private fun settled() { await { !home.busy && space.visible.all { !it.busy && it.active != null } } }
    private fun create(name: String,board: Boolean=false): NotebookModel {
        home.create(name,PaperSize.A4,600f,800f,PageTemplate.BLANK,board)
        settled()
        return active
    }
    private fun split(): Pair<NotebookModel,NotebookModel> {
        val first = create("left")
        val second = create("right")
        space.toggle()
        settled()
        assertTrue(space.paired)
        return second to first
    }
    @Before fun start() { space.resize(.5f) }
    @After fun close() { store.clear(); app.library.close() }

    @Test fun bothViewsReceiveFirstPenAndCrossPanePalmDoesNotAbortStrokeOrStealFocus() {
        val (a,b) = split()
        InkViewHarness(a,lifecycle=a.life).use { left ->
            InkViewHarness(b,lifecycle=b.life).use { right ->
                left.event(100,ACTION_DOWN,true,120f to 160f)
                assertSame(a,active)
                right.event(105,ACTION_DOWN,false,160f to 170f)
                right.event(109,ACTION_UP,false,160f to 170f)
                assertSame(a,active)
                left.event(120,ACTION_MOVE,true,135f to 165f)
                left.event(140,ACTION_UP,true,180f to 180f)
                assertEquals(3,(a.active!!.scene.elements.single() as StrokeElement).points.size)
                right.stroke(500)
                assertSame(b,active)
                assertEquals(1,b.active!!.scene.elements.size)
                left.event(1000,ACTION_DOWN,false,180f to 180f)
                left.event(1010,ACTION_UP,false,180f to 180f)
                assertSame(a,active)
                assertNotSame(a.active,b.active)
                assertNotSame(a.active!!.history,b.active!!.history)
                assertNull(a.life.peer(left.view))
                b.edit { undo() }
                assertEquals(1,a.active!!.scene.elements.size)
                assertTrue(b.active!!.scene.elements.isEmpty())
                b.edit { redo() }
                right.event(2000,ACTION_DOWN,true,160f to 180f)
                space.stop(5000)
                for (model in listOf(a,b)) {
                    val pane = model.active!!
                    assertEquals(pane.scene,runBlocking { app.store.read(pane.documentId,pane.pageId) }.scene)
                }
                assertEquals(2,b.active!!.scene.elements.size)
            }
        }
    }

    @Test fun repeatedDividerResizeRetiresBothOldBuffersAndKeepsIndependentViewports() {
        val (a,b) = split()
        InkViewHarness(a,lifecycle=a.life).use { left ->
            InkViewHarness(b,lifecycle=b.life).use { right ->
                val before = b.active!!.viewport
                left.pinch(100)
                assertNotEquals(before,a.active!!.viewport)
                assertEquals(before,b.active!!.viewport)
                for (f in listOf(.1f,.4f,.6f,.9f,.5f)) {
                    space.resize(f)
                    assertEquals(f.coerceIn(.25f,.75f),space.ratio)
                    val w = (1600*space.ratio).toInt()
                    left.resize(w,1080)
                    right.resize(1600-w,1080)
                    left.current.present()
                    right.current.present()
                }
                for (harness in listOf(left,right)) {
                    assertTrue(harness.history.dropLast(1).all { it.released })
                    harness.advance(3100)
                    assertFalse(harness.current.released)
                    harness.stroke(5000)
                }
                assertEquals(1,a.active!!.scene.elements.size)
                assertEquals(1,b.active!!.scene.elements.size)
            }
        }
    }

    @Test fun tabsRetainHistoryDirectionAndRejectDoubleOpenThenSoftDeleteClosesHiddenTab() {
        val (a,b) = split()
        val first = a.book!!
        val pane = a.active!!
        a.toggleLayout()
        settled()
        assertFalse(a.continuous)
        assertFalse(pane.continuous)
        assertTrue(b.active!!.continuous)
        assertTrue(b.continuous)
        home.open(first)
        settled()
        assertSame(a,active)
        assertEquals(2,space.tabs.size)
        assertNotEquals(space.left,space.right)
        val board = create("board",true)
        assertFalse(board.continuous)
        assertTrue(b.continuous)
        home.open(first)
        settled()
        assertSame(pane,active.active)
        assertFalse(active.continuous)
        space.shelf()
        settled()
        home.remove(first.id,false)
        settled()
        assertFalse(first.id in space.tabs)
        assertTrue(runBlocking { dao.document(first.id)!!.isTrashed })
        home.open(b.book!!)
        settled()
        space.closeTab(board.book!!.id)
        settled()
        space.closeTab(b.book!!.id)
        settled()
        assertNull(space.current)
    }

    @Test fun switchingAndClosingFinishLiveInputAndFlushBeforeViewRemoval() {
        val a = create("one")
        val b = create("two")
        InkViewHarness(b,lifecycle=b.life).use {
            it.event(100,ACTION_DOWN,true,170f to 220f)
            home.open(a.book!!)
            settled()
            assertSame(a,active)
            assertEquals(1,runBlocking { app.store.read(b.book!!.id,b.active!!.pageId) }.scene!!.elements.size)
        }
        val pane = a.active!!
        InkViewHarness(a,lifecycle=a.life).use {
            it.event(200,ACTION_DOWN,true,170f to 220f)
            space.closeTab(pane.documentId)
            settled()
        }
        assertEquals(1,runBlocking { app.store.read(pane.documentId,pane.pageId) }.scene!!.elements.size)
        assertSame(b,active)
    }

    private fun key(code: Int,meta: Int=0,text: Boolean=false) =
        active.shortcut(KeyEvent(0,10,KeyEvent.ACTION_DOWN,code,0,meta),text)

    @Test fun keyboardRoutesToFocusAndLeavesTextEntryAlone() {
        val (a,b) = split()
        space.focus(a)
        val ctrl = KeyEvent.META_CTRL_ON
        val both = ctrl or KeyEvent.META_SHIFT_ON
        val pane = a.active!!
        pane.add(TextElement("t",Bounds(12f,12f,55f,55f),-1,1,"a"))
        assertTrue(key(KeyEvent.KEYCODE_Z,ctrl))
        assertTrue(pane.scene.elements.isEmpty())
        assertTrue(key(KeyEvent.KEYCODE_Y,ctrl))
        assertEquals(1,pane.scene.elements.size)
        key(KeyEvent.KEYCODE_Z,ctrl)
        assertTrue(key(KeyEvent.KEYCODE_Z,both))
        assertEquals(1,pane.scene.elements.size)
        for ((i,k) in listOf(KeyEvent.KEYCODE_P,KeyEvent.KEYCODE_B,KeyEvent.KEYCODE_H,
            KeyEvent.KEYCODE_D,KeyEvent.KEYCODE_L).withIndex()) {
            for (code in listOf(k,KeyEvent.KEYCODE_1+i)) {
                assertTrue(key(code))
                assertEquals(BrushType.entries[i],pane.tools.preset.brush)
                assertFalse(key(code,text=true))
            }
        }
        key(KeyEvent.KEYCODE_E)
        assertEquals(Tool.ERASER,pane.tools.tool)
        key(KeyEvent.KEYCODE_S)
        assertEquals(Tool.LASSO,pane.tools.tool)
        assertEquals(Tool.INK,b.active!!.tools.tool)
        key(KeyEvent.KEYCODE_T)
        assertTrue(a.rich!!.placingText)
        a.beginText(pane,Vec2(30f,40f))
        for (k in listOf(KeyEvent.KEYCODE_Z,KeyEvent.KEYCODE_Y,KeyEvent.KEYCODE_BACKSLASH)) assertFalse(key(k,ctrl))
        assertFalse(key(KeyEvent.KEYCODE_F11))
        assertFalse(key(KeyEvent.KEYCODE_DPAD_RIGHT))
        a.rich!!.draft = null
        a.addPage()
        settled()
        for ((prev,next) in listOf(KeyEvent.KEYCODE_PAGE_UP to KeyEvent.KEYCODE_PAGE_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT to KeyEvent.KEYCODE_DPAD_RIGHT,KeyEvent.KEYCODE_DPAD_UP to KeyEvent.KEYCODE_DPAD_DOWN)) {
            key(prev)
            settled()
            assertEquals(0,a.index)
            key(next)
            settled()
            assertEquals(1,a.index)
        }
        key(KeyEvent.KEYCODE_F11)
        assertTrue(a.immersive && b.immersive)
        key(KeyEvent.KEYCODE_F,both)
        assertFalse(a.immersive)
        key(KeyEvent.KEYCODE_BACKSLASH,ctrl)
        settled()
        assertFalse(space.paired)
    }

    @Test fun sideKeyModesPersistAcrossSessionsAndTemporaryBrushDoesNotChangePen() {
        val (a,b) = split()
        assertEquals(SideAction.ERASE,a.settings.side)
        for (side in SideAction.entries) {
            a.settings.changeSide(side)
            InkSettings(app.getSharedPreferences("pens",0)).use { assertEquals(side,it.side) }
            val tools = a.active!!.tools
            val changed = a.sideTools(tools,false)
            when (side) {
                SideAction.ERASE -> assertEquals(Tool.ERASER,changed.tool)
                SideAction.SELECT -> assertEquals(Tool.LASSO,changed.tool)
                SideAction.PREVIOUS -> assertEquals(a.previousBrush,changed.preset)
            }
            assertEquals(tools,a.active!!.tools)
            assertEquals(Tool.INK,b.active!!.tools.tool)
        }
        InkViewHarness(a,lifecycle=a.life).use { h ->
            fun sample(time: Long,action: Int) {
                val prop = PointerProperties().apply { id=0; toolType=TOOL_TYPE_STYLUS }
                val pos = PointerCoords().apply { x=time.toFloat(); y=170f; pressure=.5f }
                val e = MotionEvent.obtain(100,time,action,1,arrayOf(prop),arrayOf(pos),0,
                    BUTTON_STYLUS_PRIMARY,1f,1f,1,0,InputDevice.SOURCE_STYLUS,0)
                try { h.view.onTouchEvent(e) } finally { e.recycle() }
            }
            sample(100,ACTION_DOWN)
            sample(150,ACTION_UP)
            assertSame(a,active)
            assertEquals(BrushType.BALLPOINT,(a.active!!.scene.elements.single() as StrokeElement).brushType)
            assertEquals(BrushType.FOUNTAIN_PEN,a.active!!.tools.preset.brush)
        }
    }

    @Test fun missingPdfPreservesOtherResultsAndSignalsIncompleteSearch() = runBlocking {
        val doc = DocumentEntity("missing",null,"Test title","PDF",600f,800f,"BLANK",PDF_DOCUMENT)
        dao.importPdf(doc,listOf(PageEntity("p","missing",0,600f,800f,"BLANK",0)))
        val note = doc.copy(id="other",type=PAGED_NOTEBOOK,paperSize="A4")
        dao.create(note,PageEntity("a","other",0,600f,800f,"BLANK"))
        app.store.save("other",PageScene("a",600f,800f,listOf(TextElement("t",Bounds(10f,20f,70f,90f),1,0,"Test"))))
        assertEquals(3,space.search("Test").size)
        assertNotNull(space.searchWarning)
        dao.softDelete("missing",false)
        assertEquals(2,space.search("Test").size)
        assertNull(space.searchWarning)
    }

    @Test fun validatedFullRestoreRequiresConsentAndSingleImportKeepsExistingTabs() {
        val model = create("old")
        val doc = model.book!!
        val archive = LibraryBackup(app.filesDir,app.library,app.store,::extractArchivePdf)
        val full = app.cacheDir.resolve("full.zip")
        val single = app.cacheDir.resolve("single.zip")
        runBlocking {
            archive.export(full)
            archive.export(single,doc.id)
        }
        space.restore(android.net.Uri.fromFile(single))
        settled()
        assertSame(model,active)
        assertEquals(2,runBlocking { dao.allDocs() }.size)
        for (accept in listOf(false,true)) {
            space.restore(android.net.Uri.fromFile(full))
            await { space.confirmRestore != null }
            assertSame(model,active)
            space.confirmRestore!!.complete(accept)
            settled()
            if (accept) {
                assertNull(space.current)
                assertTrue(space.tabs.isEmpty())
                assertEquals(listOf(doc),runBlocking { dao.allDocs() })
            } else {
                assertSame(model,active)
                assertEquals(2,runBlocking { dao.allDocs() }.size)
            }
        }
    }

    @Test fun compactTabActionsAreWiredToTheVisibleViews() {
        val (a,b) = split()
        ComposePanel { WorkspaceUi(space) }.use { panel ->
            panel.label("左右分屏")
            panel.click(a.book!!.title)
            settled()
            panel.idle()
            assertSame(a,active)
            panel.click("关闭标签 "+b.book!!.title)
            settled()
            panel.idle()
            assertFalse(space.paired)
            panel.inkView()
        }
    }
}
