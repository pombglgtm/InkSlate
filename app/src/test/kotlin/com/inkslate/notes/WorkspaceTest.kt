package com.inkslate.notes

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.Looper
import android.view.*
import android.view.MotionEvent.*
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.platform.ViewRootForTest
import androidx.core.view.descendants
import androidx.compose.ui.unit.dp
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
    @Test fun readingPositionsCoalesceScrollFlushEachTabExcludeBoardsAndClearAfterPurge() {
        val prefs = app.getSharedPreferences("pens",0)
        val a = create("阅读 A")
        val doc = a.book!!
        val key = "reading.${doc.id}"
        repeat(5) { a.addPage(); settled() }
        val pages = a.pages
        val saved = mutableListOf<String?>()
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _,changed ->
            if (changed==key) saved += prefs.getString(key,null)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        try {
            for (i in 1..4) {
                a.focus(i,a.reset)
                await { a.index==i }
            }
            assertTrue(saved.toString(),saved.isEmpty())
            shadowOf(Looper.getMainLooper()).idleFor(300,TimeUnit.MILLISECONDS)
            assertEquals(listOf("4:${pages[4].id}"),saved)
            repeat(6) { a.focus(4,a.reset); settled() }
            shadowOf(Looper.getMainLooper()).idleFor(300,TimeUnit.MILLISECONDS)
            assertEquals(1,saved.size)
            a.focus(2,a.reset)
            await { a.index==2 }
            val b = create("阅读 B")
            assertEquals("2:${pages[2].id}",prefs.getString(key,null))
            assertEquals(2,saved.size)
            b.addPage()
            settled()
            val second = b.book!!
            space.closeTab(checkNotNull(space.opened(doc.id)).paneId)
            settled()
            home.open(doc)
            settled()
            assertNotSame(a,active)
            assertEquals(pages[2].id,active.active!!.pageId)
            assertEquals("1:${b.pages[1].id}",prefs.getString("reading.${second.id}",null))
            active.toggleLayout()
            settled()
            assertFalse(active.continuous)
            val board = create("无限",true)
            assertFalse(prefs.contains("reading.${board.book!!.id}"))
            home.remove(doc.id,false)
            settled()
            assertTrue(prefs.contains(key))
            home.purge(doc.id,false)
            settled()
            shadowOf(Looper.getMainLooper()).idleFor(500,TimeUnit.MILLISECONDS)
            assertFalse(prefs.contains(key))
            assertFalse(prefs.contains("continuous.${doc.id}"))
            assertTrue(prefs.contains("reading.${second.id}"))
        } finally { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    @Test fun invalidPreferencesAndStaleHitsCannotCorruptAnotherReadingPosition() {
        val prefs = app.getSharedPreferences("pens",0)
        val a = create("安全回退")
        val doc = a.book!!
        a.addPage()
        settled()
        val key = "reading.${doc.id}"
        val last = a.active!!.pageId
        space.closeTab(checkNotNull(space.opened(doc.id)).paneId)
        settled()
        val stale = GlobalHit(doc.id,doc.title,"文本框","已删","missing",1,-1)
        home.action { space.show(doc,hit=stale) }
        settled()
        assertTrue(home.notice.orEmpty().contains("已移除"))
        assertEquals("1:$last",prefs.getString(key,null))
        home.open(doc)
        settled()
        assertEquals(last,active.active!!.pageId)
        for (bad in listOf("","-9:gone","bad:$last","98765432123456:gone",null)) {
            space.closeTab(checkNotNull(space.opened(doc.id)).paneId)
            settled()
            if (bad==null) prefs.edit().putInt(key,3).apply() else prefs.edit().putString(key,bad).apply()
            home.open(doc)
            settled()
            assertEquals(0,active.index)
        }
    }

    @Test fun explicitSearchWinsEvenWhenAScrollIsWaitingAndSurvivesAnotherReopen() {
        val before = create("搜索")
        val doc = before.book!!
        repeat(4) { before.addPage(); settled() }
        val hit = GlobalHit(doc.id,doc.title,"文本框","匹配",before.pages[1].id,1,-1)
        fun explicit() {
            home.action { space.show(doc,hit=hit) }
            settled()
            shadowOf(Looper.getMainLooper()).idleFor(500,TimeUnit.MILLISECONDS)
            assertEquals(1,active.index)
            assertEquals(hit.pageId,active.active!!.pageId)
            assertEquals(hit.pageId to 0,active.rich!!.focusText)
        }
        space.closeTab(checkNotNull(space.opened(doc.id)).paneId)
        settled()
        explicit()
        active.focus(3,active.reset)
        await { active.index==3 }
        explicit()
        space.closeTab(checkNotNull(space.opened(doc.id)).paneId)
        settled()
        home.open(doc)
        settled()
        assertEquals(hit.pageId,active.active!!.pageId)
    }

    @Before fun start() { space.resize(.5f) }
    @After fun close() { store.clear(); app.library.close() }

    @Test @Config(qualifiers="w1024dp-h780dp")
    fun dividerKeepsBothViewsStableUntilUpAndDiscardsCancelledMovement() {
        split()
        ComposePanel { WorkspaceUi(space) }.use { panel ->
            val panes = panel.inkViews()
            assertEquals(2,panes.size)
            val initial = panes.map { it.width }
            assertTrue(initial.all { it > 0 })
            val sizes = mutableListOf<Int>()
            panes.forEach { pane -> pane.addOnLayoutChangeListener { _,l,_,r,_,old,_,end,_ ->
                if (r-l != end-old) sizes.add(r-l)
            } }
            val position = IntArray(2)
            panes.first().getLocationInWindow(position)
            val x = panel.root.width*.5f
            val y = position[1]+panes.first().height*.5f
            val down = android.os.SystemClock.uptimeMillis()
            fun send(action: Int,offset: Float) {
                val e = MotionEvent.obtain(down,android.os.SystemClock.uptimeMillis(),action,x+offset,y,0)
                try { panel.root.dispatchTouchEvent(e) } finally { e.recycle() }
                panel.idle()
            }
            send(ACTION_DOWN,0f)
            repeat(10) { send(ACTION_MOVE,x*(it+1)*.07f) }
            println("divider moves=10 ratio=${space.ratio} paneWidthChanges=${sizes.size}")
            assertEquals(.5f,space.ratio,0f)
            assertTrue(sizes.isEmpty())
            panel.label("75% / 25%")
            send(ACTION_CANCEL,x*.7f)
            assertEquals(.5f,space.ratio,0f)
            assertTrue(runCatching { panel.label("75% / 25%") }.isFailure)
            send(ACTION_DOWN,0f)
            send(ACTION_MOVE,x*.7f)
            panel.windowFocus(false)
            send(ACTION_UP,x*.7f)
            assertEquals(.5f,space.ratio,0f)
            assertTrue(runCatching { panel.label("75% / 25%") }.isFailure)
            panel.windowFocus(true)
            send(ACTION_DOWN,0f)
            send(ACTION_MOVE,x*.7f)
            space.focus(space.visible.first { it !== space.current })
            panel.idle()
            send(ACTION_UP,x*.7f)
            assertEquals(.5f,space.ratio,0f)
            assertTrue(runCatching { panel.label("75% / 25%") }.isFailure)
            send(ACTION_DOWN,0f)
            send(ACTION_MOVE,-x*.4f)
            send(ACTION_MOVE,-x*.8f)
            assertEquals(.5f,space.ratio,0f)
            panel.label("25% / 75%")
            send(ACTION_UP,-x*.8f)
            assertEquals(.25f,space.ratio,0f)
            panel.label("左右分屏")
            println("divider up sizes=$sizes before=$initial after=${panes.map { it.width }}")
            assertEquals(2,sizes.size)
            assertEquals(panes,panel.inkViews())
            assertTrue(runCatching { panel.label("25% / 75%") }.isFailure)
            val left = (panes[0].width-panes[1].width)*.5f
            send(ACTION_DOWN,left)
            send(ACTION_MOVE,x*.8f)
            assertEquals(.25f,space.ratio,0f)
            send(ACTION_UP,x*.8f)
            panel.label("左右分屏")
            assertEquals(.75f,space.ratio,0f)
            assertEquals(4,sizes.size)
            assertEquals(panes,panel.inkViews())
        }
    }

    @Test @Config(qualifiers="w1024dp-h780dp")
    fun dividerDropsUnfinishedRatioWhenParentChangesSizeOrPairCloses() {
        split()
        val height = mutableIntStateOf(300)
        ComposePanel {
            PaneSplit(active,Modifier.fillMaxWidth().height(height.intValue.dp)) {}
        }.use { panel ->
            val x = panel.root.width*.5f
            fun send(action: Int) {
                val now = android.os.SystemClock.uptimeMillis()
                val e = MotionEvent.obtain(now,now,action,if (action == ACTION_DOWN) x else x*1.8f,120f,0)
                try { panel.root.dispatchTouchEvent(e) } finally { e.recycle() }
                panel.idle()
            }
            repeat(2) { i ->
                send(ACTION_DOWN)
                send(ACTION_MOVE)
                panel.label("75% / 25%")
                if (i == 0) height.intValue = 400 else {
                    space.toggle()
                    settled()
                    assertFalse(space.paired)
                }
                panel.idle()
                assertTrue(runCatching { panel.label("75% / 25%") }.isFailure)
                send(ACTION_UP)
                assertEquals(.5f,space.ratio,0f)
            }
        }
    }

    @Test fun splitFocusRetiresHiddenObjectAndRejectsLateSceneCommit() {
        val (a,b) = split()
        InkViewHarness(a,lifecycle=a.life).use { h ->
            val pane = a.active!!
            val note = TextElement("n",Bounds(100f,110f,320f,370f),Color.BLACK,1,"note")
            pane.add(note)
            a.selectElement(pane,note.id)
            h.view.update(a.revision,false)
            val p = pane.viewport.screen(note.handles().first())
            h.event(1000,ACTION_DOWN,true,p.x to p.y)
            h.event(1010,ACTION_MOVE,true,p.x+18 to p.y+34)
            h.view.overlay.draw(Canvas())
            h.advance()
            assertEquals(note.id,h.current.painter.frame.sheets.single().hiddenId)
            space.focus(b)
            assertNull(h.view.overlay.preview)
            assertNull(h.current.painter.frame.sheets.single().hiddenId)
            assertEquals(note,pane.selectedBox())
            space.focus(a)
            h.current.present()
            h.advance()
            assertNull(h.view.overlay.preview)
            assertEquals(note,h.current.frames.last().sheets.single().selectedBox)
            assertTrue(h.current.previews.isEmpty())
        }
    }

    @Test fun resizeBurstCoalescesTwoPanesAndRetiresRealInkExactlyOnce() {
        val (a,b) = split()
        InkViewHarness(a,lifecycle=a.life).use { left ->
            InkViewHarness(b,lifecycle=b.life).use { right ->
                left.event(1000,ACTION_DOWN,true,110f to 140f)
                left.event(1010,ACTION_MOVE,true,140f to 170f)
                val views = listOf(left,right)
                repeat(120) { i ->
                    left.resize(801+i,1080,0)
                    right.resize(799-i,1080,8)
                }
                println("resize 120x8ms creates=${views.map { it.history.size }} releases=${views.map { h -> h.history.count { it.released } }}")
                assertEquals(listOf(2,2),views.map { it.history.size })
                assertTrue(views.all { it.history.all { previous -> previous.released && true !in previous.commits } })
                assertTrue(views.all { it.view.veil.isShown })
                left.advance(130)
                assertEquals(listOf(3,3),views.map { it.history.size })
                assertEquals(listOf(920,680),views.map { it.current.width })
                assertTrue(views.all { it.current.commits == listOf(false) })
                val stroke = a.active!!.scene.elements.single() as StrokeElement
                assertEquals(listOf(1000L,1010L),stroke.points.map { it.timestampMs })
                views.forEach { it.current.present() }
                left.advance(3100)
                assertTrue(views.all { it.history.size == 3 && !it.current.released && !it.view.veil.isShown })
            }
        }
    }

    @Test fun isolatedResizeRebuildsAsSoonAsOldBuffersRetire() {
        val note = create("resize")
        InkViewHarness(note).use { h ->
            val old = h.current
            old.present()
            h.advance()
            assertFalse(h.view.veil.isShown)
            h.resize(720,980,0)
            println("isolated t=0 retired=${old.released} created=${h.history.size}")
            assertTrue(old.released)
            assertTrue(old.coveredAtRelease)
            assertTrue(h.view.veil.isShown)
            val snapshot = checkNotNull(h.view.veil.snapshot)
            assertEquals(2,h.history.size)
            assertEquals(1,h.current.tickets.size)
            old.present()
            h.advance(30)
            assertSame(snapshot,h.view.veil.snapshot)
            h.current.present()
            h.advance(0)
            assertFalse(h.view.veil.isShown)
            assertNull(h.view.veil.snapshot)
            assertFalse(snapshot.isRecycled)
        }
    }

    @Test fun resizeTimesOutAt900msAndNeverAllocatesDuringLostRelease() {
        val note = create("no release")
        val h = InkViewHarness(note)
        h.use {
            val old = h.current.apply { deferredRelease = true }
            old.present()
            h.advance()
            h.surfaceChanged(740,1000,waitMs=0)
            h.advance(899)
            assertTrue(h.view.veil.isShown)
            h.advance(1)
            assertFalse(h.view.veil.isShown)
            assertNull(h.view.veil.snapshot)
            h.advance(2010)
            h.resize(710,1000,8)
            h.resize(700,1000,120)
            assertEquals(1,h.history.size)
            val retry = (0 until h.view.childCount).map { h.view.getChildAt(it) }
                .filterIsInstance<android.widget.Button>().single()
            assertTrue(retry.isShown)
            assertFalse(h.view.veil.isShown)
            retry.performClick()
            h.advance()
            assertEquals(2,h.history.size)
            old.completion!!()
            h.current.present()
            h.advance()
            assertEquals(2,h.history.size)
            h.resize(680,990,0)
            assertTrue(h.view.veil.isShown)
        }
        assertNull(h.view.veil.snapshot)
        assertEquals(View.INVISIBLE,h.view.veil.visibility)
    }

    @Test fun pageJumpDuringResizeDropsOldRasterAndRejectsItsTicketBeforeOrAfterViewUpdate() {
        val note = create("turn")
        note.addPage()
        settled()
        InkViewHarness(note,lifecycle=note.life).use { h ->
            h.current.present()
            h.advance()
            for ((i,early) in listOf(false,true).withIndex()) {
                val from = note.index
                h.resize(702+i,899,0)
                val current = h.current
                val bitmap = checkNotNull(h.view.veil.snapshot)
                val previous = current.tickets.last()
                note.jump(1-from)
                settled()
                assertNotEquals(from,note.index)
                fun verifyCovered() {
                    assertTrue(h.view.veil.isShown)
                    assertNull(h.view.veil.snapshot)
                    assertFalse(bitmap.isRecycled)
                }
                if (early) {
                    current.painter.presented(previous)
                    h.advance(0)
                    verifyCovered()
                }
                h.view.update(note.revision,note.dark)
                verifyCovered()
                current.painter.presented(previous)
                h.advance(40)
                verifyCovered()
                assertTrue(current.tickets.last()>previous)
                assertSame(note.active,current.frames.last().sheets.first().pane)
                current.present()
                h.advance(120)
                assertFalse(h.view.veil.isShown)
            }
            // A holder callback can also arrive after a jump but before the Compose update.
            note.jump(1-note.index)
            settled()
            h.resize(730,899,0)
            assertTrue(h.view.veil.isShown)
            assertNull(h.view.veil.snapshot)
            assertSame(note.active,h.current.frames.last().sheets.first().pane)
            h.current.present()
            h.advance(0)
            assertFalse(h.view.veil.isShown)
        }
    }

    @Test fun keyboardBrushRoundTripPreservesEachWidthAndColor() {
        val note = create("brush")
        val pen = Preset(BrushType.FOUNTAIN_PEN,Color.RED,7.5f)
        note.setTools(PenBox(preset=pen))
        assertTrue(note.shortcut(KeyEvent(KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_H),false))
        assertTrue(note.shortcut(KeyEvent(KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_P),false))
        println("keyboard roundtrip=${note.active!!.tools.preset}")
        assertEquals(pen,note.active!!.tools.preset)
    }

    @Test fun splitEditorsShareEyeModeAndInputPreferenceWithoutSharingScenes() {
        val (a,b) = split()
        a.dark = true
        a.setTools(a.active!!.tools.copy(stylusOnly=false))
        println("other pane dark=${b.dark} stylusOnly=${b.active!!.tools.stylusOnly}")
        assertTrue(b.dark)
        assertFalse(b.active!!.tools.stylusOnly)
        assertNotSame(a.active!!.scene,b.active!!.scene)
        assertNotSame(a.active!!.history,b.active!!.history)
    }

    @Test fun fiveBrushMemoriesSurviveRestartAndTemporarySideDoesNotOverwriteTheActivePen() {
        val (a,b) = split()
        space.focus(a)
        val prefs = app.getSharedPreferences("pens",0)
        val pens = BrushType.entries.mapIndexed { i,type ->
            Preset(type,Color.rgb(10+i,70+i,100+i),i+2.5f,if (type==BrushType.HIGHLIGHTER) .62f else .38f)
        }
        for (pen in pens) a.setTools(a.active!!.tools.copy(preset=pen))
        for ((i,pen) in pens.withIndex()) {
            assertTrue(key(KeyEvent.KEYCODE_1+i))
            assertEquals(pen,a.active!!.tools.preset)
            assertEquals(pen,b.active!!.tools.preset)
        }
        assertTrue(key(KeyEvent.KEYCODE_H))
        assertTrue(key(KeyEvent.KEYCODE_P))
        // A colour or width adjustment is not another brush switch.
        for (style in listOf(pens.first().copy(width=9f),pens.first().copy(color=Color.GREEN),pens.first())) {
            a.setTools(a.active!!.tools.copy(preset=style))
            assertEquals(pens[2],a.previousBrush)
            assertEquals(pens[2],b.previousBrush)
        }
        a.settings.changeSide(SideAction.PREVIOUS)
        InkViewHarness(a,lifecycle=a.life).use { h ->
            h.sideSample(100,ACTION_DOWN)
            h.sideSample(130,ACTION_MOVE)
            h.sideSample(160,ACTION_UP)
            val stroke = a.active!!.scene.elements.single() as StrokeElement
            assertEquals(pens[2].color,stroke.colorArgb)
            assertEquals(.62f,stroke.alpha,0f)
            assertEquals(pens.first(),a.settings.readPen().preset)
        }
        a.setTools(a.sideTools(a.active!!.tools,true))
        assertEquals(pens[2],b.active!!.tools.preset)
        a.toggleLayout()
        settled()
        a.dark = true
        a.setTools(a.active!!.tools.copy(stylusOnly=false))
        for (dock in Dock.entries) {
            a.settings.changeDock(dock)
            assertEquals(dock,b.settings.dock)
            InkSettings(prefs).use { restored ->
                assertEquals(dock,restored.dock)
                assertTrue(restored.dark)
                assertFalse(restored.readPen().stylusOnly)
                assertEquals(pens,BrushType.entries.map(restored::remembered))
                assertEquals(pens[2],restored.readPen().preset)
                assertEquals(pens.first(),restored.previous())
            }
        }
        assertFalse(prefs.getBoolean("continuous."+a.book!!.id,true))
        assertTrue(b.continuous)
    }

    @Test @Config(qualifiers="w840dp-h800dp") @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun customizingQuickSlotsByTapOrHoldKeepsMarkerStyleAndFreePickerIndependent() {
        val (a,b) = split()
        val marker = Preset(BrushType.HIGHLIGHTER,Color.rgb(24,36,58),31.5f,.61f)
        a.setTools(a.active!!.tools.copy(preset=marker))
        ComposePanel { Editor(a,a.book!!,a.life) {} }.use { ui ->
            val host = ui.root.descendants.filterIsInstance<ViewRootForTest>().first()
            fun press(hex: String,long: Boolean=false) {
                fun nodes(n: SemanticsNode): List<SemanticsNode> = listOf(n) + n.children.flatMap(::nodes)
                val box = nodes(host.semanticsOwner.rootSemanticsNode).single {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("快捷颜色 $hex") == true
                }.boundsInRoot
                assertTrue(box.width > 0 && box.height > 0)
                val down = android.os.SystemClock.uptimeMillis()
                fun send(action: Int) {
                    val e = MotionEvent.obtain(down,android.os.SystemClock.uptimeMillis(),action,
                        box.center.x,box.center.y,0)
                    try { host.view.dispatchTouchEvent(e) } finally { e.recycle() }
                    ui.idle()
                }
                send(ACTION_DOWN)
                if (long) {
                    shadowOf(Looper.getMainLooper()).idleFor(ViewConfiguration.getLongPressTimeout()+20L,TimeUnit.MILLISECONDS)
                    ui.idle()
                }
                send(ACTION_UP)
            }
            fun pen(hex: String) {
                val expected = marker.copy(color=parseRgb(hex)!!)
                assertEquals(expected,a.active!!.tools.preset)
                assertEquals(expected,b.active!!.tools.preset)
            }
            val prefs = app.getSharedPreferences("pens",0)
            fun slots(vararg values: String) {
                val expected = values.toList()
                assertEquals(expected,a.settings.quickColors.map(::rgbHex))
                assertEquals(expected,b.settings.quickColors.map(::rgbHex))
                InkSettings(prefs).use { assertEquals(expected,it.quickColors.map(::rgbHex)) }
            }
            press("#225DD4")
            pen("#225DD4")
            press("#225DD4")
            ui.label("自定义快捷色 2")
            ui.click("松青 #14786C")
            ui.label("快捷颜色 #14786C")
            pen("#14786C")
            press("#C63D48",long=true)
            pen("#14786C")
            ui.label("自定义快捷色 3")
            ui.recordV1("slot-3-hold")
            ui.click("调色与输入色值")
            ui.edit { ui.find { SemanticsActions.SetText in it }[SemanticsActions.SetText].action!!(
                androidx.compose.ui.text.AnnotatedString("#945ca2")) }
            ui.recordV1("slot-3-hsv")
            ui.click("保存并使用")
            pen("#945CA2")
            slots("#18243A","#14786C","#945CA2","#FFBF25")
            assertTrue(a.palette.custom.isEmpty())
            ui.label("快捷颜色 #945CA2")
            ui.click("颜色与粗细")
            ui.click("纯黑 #000000")
            pen("#000000")
            slots("#18243A","#14786C","#945CA2","#FFBF25")
            for (hex in listOf("#18243A","#14786C","#945CA2","#FFBF25")) ui.label("快捷颜色 $hex")
            press("#14786C",long=true)
            ui.click("恢复默认 4 色")
            pen("#000000")
            slots("#18243A","#225DD4","#C63D48","#FFBF25")
            for (hex in listOf("#18243A","#225DD4","#C63D48","#FFBF25")) ui.label("快捷颜色 $hex")
        }
    }

    @Test @Config(qualifiers="w360dp-h700dp")
    fun anOccupiedPaletteDoesNotPreventChoosingANewQuickSlotColor() {
        val model = create("备选色")
        repeat(InkPalette.LIMIT) { model.palette.add(Color.rgb(10,40,it+1)) }
        val before = model.palette.custom.toList()
        assertEquals(InkPalette.LIMIT,before.size)
        ComposePanel { Editor(model,model.book!!,model.life) {} }.use { ui ->
            ui.edit { ui.label("快捷颜色 #FFBF25")[SemanticsActions.OnLongClick].action!!() }
            ui.label("自定义快捷色 4")
            ui.click("调色与输入色值")
            ui.edit { ui.find { SemanticsActions.SetText in it }[SemanticsActions.SetText].action!!(
                androidx.compose.ui.text.AnnotatedString("#018baa")) }
            ui.click("保存并使用")
            ui.label("快捷颜色 #018BAA")
            assertEquals(parseRgb("#018BAA"),model.active!!.tools.preset.color)
            assertEquals(before,model.palette.custom)
        }
    }

    @Test fun invalidQuickSlotPreferencesFallBackAsAUnitAndDuplicateSlotsKeepTheirIdentity() {
        val prefs = app.getSharedPreferences("pens",0)
        val defaults = listOf("#18243A","#225DD4","#C63D48","#FFBF25")
        InkSettings(prefs).use { tools ->
            fun assertDefault() {
                assertEquals(defaults,tools.quickColors.map(::rgbHex))
                InkSettings(prefs).use { assertEquals(defaults,it.quickColors.map(::rgbHex)) }
            }
            assertDefault()
            for (corrupt in listOf("", "#000000", "#abcdef,#123456,#abcdef,#000000,#000000",
                "#123456,#223344,#445566,##AAZZZ", "#112233,,#abcdef,#654321")) {
                prefs.edit().putString("quickColors",corrupt).apply()
                assertDefault()
            }
            prefs.edit().putBoolean("quickColors",false).apply()
            assertDefault()
            tools.setQuickColor(1,tools.quickColors[0])
            tools.setQuickColor(0,Color.WHITE)
            assertEquals(listOf("#FFFFFF","#18243A","#C63D48","#FFBF25"),tools.quickColors.map(::rgbHex))
            tools.resetQuickColors()
            assertDefault()
        }
    }

    @Test @Config(qualifiers="w420dp-h840dp")
    fun quickPensChangeOnFirstTapReopenSelectedColorAndSyncMarkerOpacity() {
        val note = create("tools")
        val pane = note.active!!
        ComposePanel { Editor(note,note.book!!,note.life) {} }.use { ui ->
            for (color in listOf("#18243A","#225DD4","#C63D48","#FFBF25")) ui.label("快捷颜色 $color")
            ui.click("快捷颜色 #225DD4")
            ui.click("快捷粗细 8")
            val pen = pane.tools.preset
            assertEquals(Preset(color=0xff225dd4.toInt(),width=8f),pen)
            ui.click("快捷颜色 #225DD4")
            ui.label("调色与输入色值")
            ui.click("关闭取色器")
            ui.click("荧光笔")
            ui.click("快捷粗细 32")
            ui.click("颜色与粗细")
            for (percent in listOf(15,65)) {
                ui.edit { ui.label("荧光笔透明度")[SemanticsActions.SetProgress].action!!(percent.toFloat()) }
                ui.label("荧光笔透明度  $percent%")
                assertEquals(percent/100f,pane.tools.preset.markerOpacity,0f)
            }
            ui.click("朱红 #C63D48")
            assertEquals(.65f,pane.tools.preset.markerOpacity,0f)
            ui.click("压感钢笔")
            assertEquals(pen,pane.tools.preset)
            ui.click("荧光笔")
            assertEquals(Preset(BrushType.HIGHLIGHTER,0xffc63d48.toInt(),32f,.65f),pane.tools.preset)
            ui.click("仅手写笔，点击允许手指书写")
            ui.click("更多")
            ui.click("切换护眼模式")
            assertTrue(note.dark)
            assertFalse(note.settings.readPen().stylusOnly)
        }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun importingPdfAndCreatingAnExcerptUseStoredClocksAndKeepTheSourceReadOnly() {
        val input = app.cacheDir.resolve("source-test.pdf")
        PDDocument().use { pdf ->
            pdf.addPage(PDPage(PDRectangle(600f,800f)))
            pdf.save(input)
        }
        home.importPdf(android.net.Uri.fromFile(input))
        settled()
        assertNull(home.message)
        val reader = active
        val original = reader.book!!
        assertEquals(PDF_DOCUMENT,original.type)
        assertTrue(original.createdAt > 0)
        assertEquals(original.createdAt,original.updatedAt)
        assertEquals(original,runBlocking { dao.document(original.id) })
        space.captured(reader,reader.pages.first(),Bounds(.1f,.2f,.7f,.6f))
        space.createNote(checkNotNull(space.capture))
        settled()
        assertTrue(home.message,space.paired)
        val target = space.visible.single { it !== reader }
        val note = target.book!!
        val saved = runBlocking { dao.document(note.id)!! }
        assertTrue(note.createdAt > 0)
        assertEquals(note.createdAt,saved.createdAt)
        assertTrue(saved.updatedAt > note.createdAt)
        val card = target.active!!.scene.cards.single()
        assertEquals(original.id,card.sourceDocId)
        assertTrue(app.filesDir.resolve("documents/${note.id}/assets/${card.assetName}").isFile)
        assertEquals(original,runBlocking { dao.document(original.id) })
    }

    private fun openPdf(): NotebookModel {
        val doc = DocumentEntity("reader",null,"Lecture","PDF",600f,800f,"BLANK",PDF_DOCUMENT)
        val folder = app.filesDir.resolve("documents/reader").apply { mkdirs() }
        PDDocument().use {
            it.addPage(PDPage(PDRectangle(600f,800f)))
            it.save(folder.resolve("source.pdf"))
        }
        runBlocking { dao.importPdf(doc,listOf(PageEntity("page",doc.id,0,600f,800f,"BLANK",0))) }
        home.open(doc)
        settled()
        return active
    }

    private fun captureOverZoom(pen: Boolean) {
        val reader = openPdf()
        val state = reader.rich!!
        ComposePanel { Editor(reader,reader.book!!,reader.life) {} }.use { ui ->
            val main = ui.inkView()
            ui.click("局部放大书写")
            ui.label("关闭放大窗")
            InkViewHarness(reader,lifecycle=reader.life).use { upper ->
                InkViewHarness(reader,dock=true,lifecycle=reader.life).use { dock ->
                    dock.resize(800,270)
                    val former = state.zoom.target!!
                    ui.click("摘录框选")
                    // Force a fresh camera layout just as the editor does when the dock disappears.
                    upper.resize(800,1100)
                    val box = state.zoom.target ?: former
                    val x = box.center.x
                    val y = if (pen) box.t else box.center.y
                    assertTrue(state.capturing)
                    upper.event(1000,ACTION_DOWN,pen,x to y)
                    assertFalse("Zoom intercepted the PDF drag",state.zoom.moving)
                    upper.event(1020,ACTION_MOVE,pen,(x+40) to (y+30))
                    upper.event(1040,ACTION_UP,pen,(x+80) to (y+60))
                    assertEquals(reader.active!!.pageId,space.capture?.page?.id)
                    assertFalse(state.capturing)
                    assertFalse(state.zoom.enabled)
                    assertNull(state.zoom.target)
                    assertSame(main,ui.inkView())
                    assertTrue(reader.active!!.scene.elements.isEmpty())
                }
            }
        }
    }

    @Test fun fingerInsideFormerZoomBoxCapturesPdf() = captureOverZoom(false)
    @Test fun penOnFormerZoomGripCapturesPdf() = captureOverZoom(true)

    @Test fun openingZoomCancelsPdfCapture() {
        val reader = openPdf()
        ComposePanel { WorkspaceUi(space) }.use { ui ->
            ui.click("摘录框选")
            assertTrue(reader.rich!!.capturing)
            ui.click("局部放大书写")
            assertFalse(reader.rich!!.capturing)
            assertTrue(reader.rich!!.zoom.enabled)
            ui.label("关闭放大窗")
        }
    }

    @Test fun splitFocusCommitsDockStrokeAndNeverRestoresZoomOrItsPreview() {
        val (a,b) = split()
        space.focus(a)
        a.toggleZoom()
        InkViewHarness(a,lifecycle=a.life).use { upper ->
            InkViewHarness(a,dock=true,lifecycle=a.life).use { dock ->
                dock.resize(800,270)
                dock.event(1000,ACTION_DOWN,true,400f to 135f)
                dock.event(1020,ACTION_MOVE,true,430f to 145f)
                val mirror = upper.current.previews.last()
                val owner = dock.current.previews.last()
                space.focus(b)
                assertSame(b,active)
                assertNull(upper.current.painter.front.plan(mirror))
                assertNull(dock.current.painter.front.plan(owner))
                space.focus(a)
                upper.view.update(a.revision,false)
                assertSame(a,active)
                assertFalse(a.rich!!.zoom.enabled)
                assertNull(a.rich!!.zoom.target)
                dock.event(1050,ACTION_UP,true,460f to 145f)
                assertEquals(2,(a.active!!.scene.elements.single() as StrokeElement).points.size)
            }
        }
    }

    @Test fun switchingTabsKeepsZoomClosedWhenReturning() {
        val a = create("one")
        val b = create("two")
        b.toggleZoom()
        home.open(a.book!!)
        settled()
        assertSame(a,active)
        home.open(b.book!!)
        settled()
        assertSame(b,active)
        assertFalse(b.rich!!.zoom.enabled)
    }

    @Test fun returningFromShelfKeepsZoomClosed() {
        val b = create("shelf")
        b.toggleZoom()
        space.shelf()
        settled()
        assertNull(space.current)
        home.open(b.book!!)
        settled()
        assertSame(b,active)
        assertFalse(b.rich!!.zoom.enabled)
    }

    @Test fun closingTheTabClosesItsZoomSession() {
        val reader = create("close")
        val zoom = reader.rich!!.zoom
        reader.toggleZoom()
        space.closeTab(reader.paneId)
        settled()
        assertNull(space.current)
        assertFalse(zoom.enabled)
    }

    @Test fun pageJumpRetainsZoomAndTargetsTheNewPage() {
        val reader = create("pages")
        reader.addPage()
        settled()
        reader.toggleZoom()
        val zoom = reader.rich!!.zoom
        InkViewHarness(reader,lifecycle=reader.life).use { upper ->
            InkViewHarness(reader,dock=true,lifecycle=reader.life).use { dock ->
                dock.resize(800,270)
                assertEquals(reader.pages[1].id,zoom.pageId)
                reader.jump(0)
                settled()
                upper.view.update(reader.revision,false)
                dock.view.update(reader.revision,false)
                assertTrue(zoom.enabled)
                assertEquals(reader.pages[0].id,zoom.pageId)
                assertNotNull(zoom.target)
                dock.stroke(1000)
                assertEquals(1,reader.active!!.scene.elements.size)
                assertTrue(reader.sessionAt(1)!!.scene.elements.isEmpty())
            }
        }
    }

    @Test fun splitWritingSharesPresetsButOnlyTheOwningDocumentCanCommitRevealOrErase() {
        val (a,b) = split()
        val p = checkNotNull(a.active)
        val q = checkNotNull(b.active)
        val mint = TapePreset()
        val next = TapePreset(46f,0xff75a9ec.toInt(),TapeStyle.STRIPED)
        a.setTools(p.tools.copy(tool=Tool.TAPE))
        b.setTools(q.tools.copy(tool=Tool.TAPE))
        InkViewHarness(a,lifecycle=a.life).use { left ->
            InkViewHarness(b,lifecycle=b.life).use { right ->
                left.event(1000,ACTION_DOWN,true,100f to 200f)
                b.settings.changeTape(next)
                b.settings.changeStabilizer(2)
                a.settings.changeStraighten(false)
                assertEquals(a.settings.writing,b.settings.writing)
                assertEquals(next,a.settings.writing.tape)
                left.event(1040,ACTION_MOVE,true,410f to 200f)
                left.event(1070,ACTION_UP,true,450f to 200f)
                val tape = p.scene.tapes.single()
                assertEquals(mint.color,tape.colorArgb)
                assertEquals(mint.width,tape.height,.001f)
                assertTrue(q.scene.elements.isEmpty())
                right.event(1300,ACTION_DOWN,true,100f to 200f)
                right.event(1340,ACTION_MOVE,true,420f to 200f)
                right.event(1380,ACTION_UP,true,450f to 200f)
                val other = q.scene.tapes.single()
                assertEquals(next.width,other.height,.001f)
                assertEquals(next.color,other.colorArgb)
                assertEquals(next.style,other.style)
                assertTrue(left.current.previews.isEmpty() && right.current.previews.isEmpty())
                left.event(1600,ACTION_DOWN,true,220f to 200f)
                left.event(1620,ACTION_UP,true,220f to 200f)
                assertTrue(p.scene.tapes.single().revealed)
                assertEquals(other,q.scene.tapes.single())
                b.setTools(q.tools.copy(tool=Tool.INK))
                val center = q.viewport.world(Vec2(250f,280f))
                val target = ShapeElement("line",Bounds(center.x-3,center.y-20,center.x+3,center.y+20),Color.BLACK,2)
                b.edit { add(target) }
                fun scrub(t: Long) {
                    right.event(t,ACTION_DOWN,true,160f to 280f)
                    for (n in 1..4) right.event(t+n*50,ACTION_MOVE,true,(if (n%2==1) 340f else 160f) to 280f)
                }
                scrub(2000)
                space.focus(a) // focus loss without UP may finalize ink but must never erase
                assertSame(target,q.element(target.id))
                assertTrue(q.scene.elements.last() is StrokeElement)
                b.edit { undo() }
                scrub(2500)
                right.event(2710,ACTION_UP,true,160f to 280f)
                assertEquals(listOf(other),q.scene.elements)
                assertEquals(listOf(tape.copy(revealed=true)),p.scene.elements)
                assertEquals(Tool.TAPE,p.tools.tool)
                b.edit { undo() }
                assertEquals(listOf(other,target),q.scene.elements)
                space.stop(5000)
                for (page in listOf(p,q))
                    assertEquals(page.scene,runBlocking { app.store.read(page.documentId,page.pageId) }.scene)
            }
        }
    }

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
        assertNull(space.opened(first.id))
        assertTrue(runBlocking { dao.document(first.id)!!.isTrashed })
        home.open(b.book!!)
        settled()
        space.closeTab(board.paneId)
        settled()
        space.closeTab(b.paneId)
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
            space.closeTab(a.paneId)
            settled()
        }
        assertEquals(1,runBlocking { app.store.read(pane.documentId,pane.pageId) }.scene!!.elements.size)
        assertSame(b,active)
    }

    private fun key(code: Int,meta: Int=0,text: Boolean=false) =
        active.shortcut(KeyEvent(0,10,KeyEvent.ACTION_DOWN,code,0,meta),text)

    @Test fun multiTapHistoryCanBeDisabledAcrossBothPanesWithoutDisablingZoomPanKeysOrButtons() {
        val (a,b) = split()
        space.focus(a)
        val pen = a.active!!
        a.edit { add(TextElement("x",Bounds(0f,0f,80f,40f),Color.BLUE,0,"test")) }
        val original = pen.scene
        val two = ACTION_POINTER_DOWN or (1 shl ACTION_POINTER_INDEX_SHIFT)
        val upTwo = ACTION_POINTER_UP or (1 shl ACTION_POINTER_INDEX_SHIFT)
        val prefs = app.getSharedPreferences("pens",0)
        InkViewHarness(a,lifecycle=a.life).use { h ->
            h.current.present()
            h.advance()
            fun tap(at:Long,count:Int) {
                val p = 300f to 360f
                val q = 390f to 360f
                val r = 480f to 360f
                h.event(at,ACTION_DOWN,false,p)
                h.event(at+10,two,false,p,q)
                if (count==3) {
                    h.event(at+20,ACTION_POINTER_DOWN or (2 shl ACTION_POINTER_INDEX_SHIFT),false,p,q,r)
                    h.event(at+30,ACTION_POINTER_UP or (2 shl ACTION_POINTER_INDEX_SHIFT),false,p,q,r)
                }
                h.event(at+40,upTwo,false,p,q)
                h.event(at+50,ACTION_UP,false,p)
            }
            tap(1000,2)
            assertTrue(pen.scene.elements.isEmpty())
            tap(1200,3)
            assertEquals(original,pen.scene)
            assertTrue(a.settings.tapHistory && b.settings.tapHistory)
            b.settings.changeTapHistory(false)
            h.advance()
            assertFalse(a.settings.tapHistory || b.settings.tapHistory || home.settings.tapHistory)
            InkSettings(prefs).use { assertFalse(it.tapHistory) }
            tap(1400,2)
            assertEquals("disabled two-finger undo",original,pen.scene)
            assertTrue(key(KeyEvent.KEYCODE_Z,KeyEvent.META_CTRL_ON))
            assertTrue(pen.scene.elements.isEmpty())
            tap(1600,3)
            assertTrue("disabled three-finger redo",pen.scene.elements.isEmpty())
            assertTrue(key(KeyEvent.KEYCODE_Y,KeyEvent.META_CTRL_ON))
            assertEquals(original,pen.scene)
            val before = pen.viewport.scale
            h.pinch(1800)
            assertTrue(pen.viewport.scale > before*2)
            val offset = pen.viewport.offset
            h.event(2100,ACTION_DOWN,false,360f to 300f)
            h.event(2110,two,false,360f to 300f,420f to 300f)
            h.event(2120,ACTION_MOVE,false,260f to 240f,320f to 240f)
            h.event(2130,upTwo,false,260f to 240f,320f to 240f)
            h.event(2140,ACTION_UP,false,260f to 240f)
            assertNotEquals(offset,pen.viewport.offset)
            assertEquals(original,pen.scene)
            assertTrue(b.active!!.scene.elements.isEmpty())
        }
        ComposePanel { Editor(a,a.book!!,a.life) {} }.use { ui ->
            ui.click("撤销")
            assertTrue(pen.scene.elements.isEmpty())
            ui.click("重做")
            assertEquals(original,pen.scene)
        }
    }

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

    private fun InkViewHarness.sideSample(time: Long,action: Int) {
        val prop = PointerProperties().apply { id=0; toolType=TOOL_TYPE_STYLUS }
        val pos = PointerCoords().apply { x=time.toFloat(); y=170f; pressure=.5f }
        val e = MotionEvent.obtain(100,time,action,1,arrayOf(prop),arrayOf(pos),0,
            BUTTON_STYLUS_PRIMARY,1f,1f,1,0,InputDevice.SOURCE_STYLUS,0)
        try { view.onTouchEvent(e) } finally { e.recycle() }
    }

    @Test fun sideKeyPreviousLaserDrawsWithItsOwnPresetWhileFountainPenStaysSelected() {
        val model = create("laser")
        val pane = model.active!!
        val pen = pane.tools
        val laser = Preset(BrushType.LASER,Color.RED,9f)
        model.settings.changeSide(SideAction.PREVIOUS)
        model.setTools(pen.copy(preset=laser))
        model.setTools(pen)
        assertEquals(BrushType.FOUNTAIN_PEN,pane.tools.preset.brush)
        assertEquals(laser,model.previousBrush)
        InkViewHarness(model,lifecycle=model.life).use { h ->
            h.sideSample(100,ACTION_DOWN)
            h.sideSample(130,ACTION_MOVE)
            val paints = mutableListOf<Paint>()
            val canvas = object : Canvas() {
                override fun drawPath(path: Path,paint: Paint) { paints.add(Paint(paint)) }
            }
            model.rich!!.laser.draw(canvas,h.current.painter.frame,1f)
            val core = paints.single { it.alpha == 255 }
            assertEquals(laser.color,core.color)
            assertEquals(laser.width,core.strokeWidth,0f)
            h.sideSample(150,ACTION_UP)
            assertEquals(pen,pane.tools)
            assertTrue(pane.scene.elements.isEmpty())
        }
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
            h.sideSample(100,ACTION_DOWN)
            h.sideSample(150,ACTION_UP)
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

    @Test fun delayedEraserPressPreservesTheLatestRadiusAndFilterFromTheOtherPane() {
        val (a,b) = split()
        space.focus(a)
        val before = a.active!!.tools
        ComposePanel { EraserButton(a,before,EraseMode.STROKE) }.use { ui ->
            b.setTools(b.active!!.tools.copy(highlighterOnly=true,eraserRadius=31f))
            ui.idle()
            val latest = a.active!!.tools
            assertEquals(31f,latest.eraserRadius,0f)
            assertTrue(latest.highlighterOnly)
            ui.click("整笔擦除")
            assertEquals(latest.copy(tool=Tool.ERASER,eraser=EraseMode.STROKE),a.active!!.tools)
        }
    }

    @Test @Config(qualifiers="w800dp-h900dp-mdpi")
    fun bothNightMenusAndTheSelectedEraserPopupSyncPreferencesWithoutSwitchingPeerTools() {
        val (a,b)=split()
        space.focus(a)
        val prefs=app.getSharedPreferences("pens",android.content.Context.MODE_PRIVATE)
        assertEquals(PdfNight.SMART,a.settings.pdfNight)
        assertEquals(Tool.INK,b.active!!.tools.tool)
        ComposePanel { Editor(a,a.book!!,a.life) {} }.use { ui ->
            ui.click("更多")
            ui.click("柔和暗膜")
            assertEquals(PdfNight.DIM,b.settings.pdfNight)
            InkSettings(prefs).use { assertEquals(PdfNight.DIM,it.pdfNight) }
            ui.click("设置")
            ui.click("智能反色（默认）")
            assertEquals(PdfNight.SMART,b.settings.pdfNight)
            ui.click("完成")
            ui.click("整笔擦除")
            assertEquals(Tool.ERASER,a.active!!.tools.tool)
            assertEquals(EraseMode.STROKE,a.active!!.tools.eraser)
            ui.click("精准切分擦除")
            assertEquals(EraseMode.PRECISION_SPLIT,a.active!!.tools.eraser)
            ui.click("精准切分擦除")
            // A Material dropdown owns a popup window, not an AlertDialog.
            fun popup(label: String): SemanticsConfiguration {
                fun nodes(n: SemanticsNode): List<SemanticsNode> = listOf(n)+n.children.flatMap(::nodes)
                for (root in android.view.inspector.WindowInspector.getGlobalWindowViews().asReversed()) {
                    if (root !is ViewGroup || root === ui.root) continue
                    for (host in root.descendants.filterIsInstance<ViewRootForTest>()) {
                        host.measureAndLayoutForTest()
                        host.updateSemanticsForTest()
                        nodes(host.semanticsOwner.rootSemanticsNode).map { it.config }.firstOrNull {
                            it.getOrNull(SemanticsProperties.Text)?.any { t -> t.text == label } == true ||
                                it.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
                        }?.let { return it }
                    }
                }
                error("Missing popup action $label")
            }
            fun click(label: String) = ui.edit { popup(label)[SemanticsActions.OnClick].action!!() }
            fun verify(radius: Float,markers: Boolean) {
                InkSettings(prefs).use { fresh ->
                    for (pen in listOf(a.active!!.tools,b.active!!.tools,fresh.readPen())) {
                        assertEquals(radius,pen.eraserRadius,0f)
                        assertEquals(markers,pen.highlighterOnly)
                    }
                    assertEquals(PdfNight.SMART,fresh.pdfNight)
                }
                assertEquals(Tool.INK,b.active!!.tools.tool)
            }
            for ((label,radius) in listOf("大" to Eraser.LARGE,"小" to Eraser.SMALL,"中" to Eraser.MEDIUM)) {
                click(label)
                verify(radius,false)
            }
            click("仅擦荧光笔")
            verify(Eraser.MEDIUM,true)
            for (radius in listOf(Eraser.MAX_RADIUS,Eraser.MIN_RADIUS,31f)) {
                ui.edit { popup("橡皮半径")[SemanticsActions.SetProgress].action!!(radius) }
                verify(radius,true)
            }
            click("仅擦荧光笔")
            verify(31f,false)
            assertEquals(EraseMode.PRECISION_SPLIT,a.active!!.tools.eraser)
        }
    }
}
