package com.inkslate.notes

import android.graphics.Bitmap
import android.os.Looper
import android.view.KeyEvent
import android.view.KeyEvent.*
import android.view.ViewGroup
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.core.view.descendants
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.inkslate.canvas.*
import kotlinx.coroutines.runBlocking
import java.io.*
import java.util.concurrent.TimeUnit
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33],application=InkApplication::class,qualifiers="w380dp-h790dp-mdpi")
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StudyControlsTest {
    private val app get() = RuntimeEnvironment.getApplication() as InkApplication
    private val store = ViewModelStore()
    private val home by lazy { ViewModelProvider(store,ViewModelProvider.AndroidViewModelFactory(app))[NotebookModel::class.java] }
    private val space by lazy { Workspace(home) }
    private fun await(done: () -> Boolean) {
        val limit = System.nanoTime()+TimeUnit.SECONDS.toNanos(12)
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.nanoTime()>limit) fail("timeout ${home.notice} / ${space.current?.notice}")
            Thread.yield()
        }
    }
    private fun ready() = await { !home.busy && space.visible.all { !it.busy && it.active!=null } }
    private fun note(count: Int): NotebookModel {
        space.resize(.5f)
        home.create("水位观测手记",PaperSize.A4,600f,800f,PageTemplate.GRID)
        ready()
        val model = checkNotNull(space.current)
        repeat(count-1) { model.addPage(); ready() }
        return model
    }
    private fun ComposePanel.record(name: String) {
        val pixels = snapshot()
        val colors = mutableSetOf<Int>()
        for (y in 0 until pixels.height step 3) for (x in 0 until pixels.width step 3)
            colors.add(pixels.getPixel(x,y))
        assertTrue("empty window $name",colors.size > 20)
        val dir = File("../build/reports/v1.1.0/samples/ui").apply { mkdirs() }
        dir.resolve("$name.png").outputStream().use { assertTrue(pixels.compress(Bitmap.CompressFormat.PNG,100,it)) }
        println("WINDOW $name ${pixels.width}x${pixels.height} sampledColors=${colors.size}")
    }
    private fun ComposePanel.type(text: String) = edit {
        find { SemanticsActions.SetText in it }[SemanticsActions.SetText].action!!(AnnotatedString(text))
    }
    @After fun close() { store.clear(); app.library.close() }

    @Test fun draftsForTheSameTextBoxKeepDifferentInputAndRejectAStaleSaveAfterFocusChange() {
        val left = note(1)
        val item = TextElement("question",Bounds(32f,64f,256f,154f),0xff223344.toInt(),0,"原文",fontSize=20f)
        left.edit { add(item) }
        home.action { space.show(left.book!!,split=true) }
        ready()
        val right = space.current!!
        assertNotSame(left,right)
        for (pane in space.visible) pane.beginText(pane.active!!,item.frame.center,item)
        ComposePanel {
            val view = space.current!!
            view.rich?.draft?.let { TextPanel(view,it) }
        }.use { ui ->
            fun input() = ui.find { SemanticsActions.SetText in it }[SemanticsProperties.EditableText].text
            ui.type("右窗答案")
            ui.click("A+")
            space.focus(left)
            ui.idle()
            assertEquals("原文",input())
            ui.label("字号  20")
            ui.type("左窗草稿")
            ui.click("A-")
            space.focus(right)
            ui.idle()
            assertEquals("右窗答案",input())
            ui.label("字号  21")
            ui.click("保存文本")
            assertNull(right.rich!!.draft)
            space.focus(left)
            ui.idle()
            assertEquals("左窗草稿",input())
            ui.label("字号  19")
            ui.click("保存文本")
            assertEquals("文本框已更改，请重新打开",left.message)
            assertEquals("左窗草稿",input())
            assertEquals(item.copy(markdownText="右窗答案",fontSize=21f),left.active!!.element(item.id))
            ui.click("取消")
            assertNull(left.rich!!.draft)
        }
    }

    @Test @Config(qualifiers="w1040dp-h740dp-mdpi")
    fun splitChoiceCreatesTwoStableAndroidViewsWithOneSharedMarkAndSeparatePageCounters() {
        val a = note(3)
        ComposePanel { WorkspaceUi(space) }.use { ui ->
            ui.click("左右分屏")
            ui.label("同文档双开（对照不同页）")
            ui.record("compare")
            ui.click("同文档双开（对照不同页）")
            ready()
            ui.idle()
            val b = space.current!!
            val cameras = ui.inkViews()
            assertEquals(2,cameras.size)
            assertNotSame(cameras.first(),cameras.last())
            assertSame(a.document,b.document)
            ui.click("添加本页书签")
            ready()
            ui.idle()
            assertTrue(a.pages[2].bookmarked)
            ui.click("上一页")
            ready()
            ui.idle()
            assertEquals(1,b.index)
            assertEquals(2,a.index)
            ui.label("2 / 3")
            ui.click("水位观测手记 · 3")
            assertSame(a,space.current)
            ui.label("3 / 3")
            ui.label("移除本页书签")
            assertEquals(cameras,ui.inkViews())
            ui.click("左右分屏")
            ready()
            ui.idle()
            assertEquals(listOf(a),space.visible)
            assertSame(cameras.first(),ui.inkView())
        }
    }

    @Test fun distantFirstPageThumbnailUsesThePeersLiveImageEvenIfItsWriteIsBlocked() {
        val a = note(8)
        val host = a.document!!
        val row = host.pages.first()
        home.action { space.show(host.book,split=true) }
        ready()
        val b = space.current!!
        b.jump(0)
        ready()
        assertNull(a.sessionAt(0))
        assertSame(a.rich!!.images,b.rich!!.images)
        assertSame(a.rich!!.assets,b.rich!!.assets)
        host.annotations.start()
        await { host.annotations.ready }
        val obstacle = File(app.filesDir,"documents/${host.book.id}/pages/${row.id}.bin.tmp")
        assertTrue(obstacle.mkdirs())
        try {
            val color = 0xff1188cc.toInt()
            val photo = Bitmap.createBitmap(192,144,Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
            val asset = runBlocking { b.rich!!.assets.store(photo) }
            val pic = ImageElement("water",Bounds(60f,30f,460f,330f),-1,0,asset.name)
            b.edit { add(pic) }
            assertEquals(8,a.index+1)
            assertEquals(listOf(0),host.filtered(PageFilter.ANNOTATED))
            assertFalse(File(obstacle.parentFile,"${row.id}.bin").exists())
            fun pixel(): Int = runBlocking { a.thumbnailFor(row) }.getPixel(83,60)
            assertEquals("stale thumbnail before the shared writer flushes",color,pixel())
            b.edit { selectOnly(pic.id); transform(delta=Vec2(0f,360f)) }
            assertNotEquals(color,pixel())
            b.edit { undo() }
            assertEquals(color,pixel())
            b.edit { selectOnly(pic.id); deleteSelection() }
            assertTrue(host.filtered(PageFilter.ANNOTATED).isEmpty())
            assertNotEquals(color,pixel())
            b.edit { undo() }
        } finally {
            assertTrue(obstacle.delete()) // this test's empty folder only
        }
        space.stop(5000)
        assertEquals(b.active!!.scene,runBlocking { app.store.read(host.book.id,row.id).scene })
    }

    @Test fun sparseGridRetainsDocumentOrdinalsAndShowsEmptyThenLiveFilteredPages() {
        val model = note(8)
        val doc = model.document!!
        ComposePanel { DocumentTools(model,model.book!!,model.life::finishInput) }.use { ui ->
            ui.click("页面与目录")
            await { doc.annotations.ready }
            ui.idle()
            ui.label("全部")
            ui.click("仅书签")
            ui.label("暂无书签，点按页码旁的书签图标即可添加")
            ui.click("仅批注")
            ui.label("这本文档还没有批注")
            model.edit { add(TapeElement("t",Bounds(120f,100f,480f,140f),0xff93decc.toInt(),1)) }
            ui.idle()
            ui.label("8 · 笔记")
            assertTrue(runCatching { ui.label("7 · 笔记") }.isFailure)
            model.edit { undo() }
            ui.idle()
            ui.label("这本文档还没有批注")
            model.edit { redo() }
            model.toggleBookmark()
            ready()
            ui.click("仅书签")
            ui.label("管理第 8 页")
            ui.label("已加书签")
            await { ui.idle(); runCatching { ui.label("第 8 页") }.isSuccess }
            ui.record("bookmark-grid")
            ui.click("全部")
            ui.click("仅批注")
            ui.label("管理第 8 页")
            ui.click("8 · 笔记")
            ready()
            assertEquals(7,model.index)
            assertEquals(1,model.completedJumps)
        }
    }

    @Test fun exportScanAndRetryAreStackedBelowThePreviousControl() {
        val model = note(1)
        val doc = model.document!!
        val page = File(app.filesDir,"documents/${doc.book.id}/pages/${doc.pages.single().id}.bin")
        page.parentFile!!.mkdirs()
        assertTrue(page.createNewFile()) // an unreadable page in this test's new notebook
        var visible by mutableStateOf(false)
        ComposePanel { if (visible) ExportOptions(model,{},{},{ fail("unexpected export") }) }.use { ui ->
            fun controls(state: String): List<SemanticsNode> {
                ui.idle()
                val root = ShadowDialog.getLatestDialog().window!!.decorView as ViewGroup
                val host = root.descendants.filterIsInstance<ViewRootForTest>().first()
                host.measureAndLayoutForTest()
                host.updateSemanticsForTest()
                fun walk(n: SemanticsNode): List<SemanticsNode> = listOf(n)+n.children.flatMap(::walk)
                val out = File("build/reports/export-layout/$state.png")
                out.parentFile!!.mkdirs()
                val pixels = ui.snapshot()
                out.outputStream().use { check(pixels.compress(Bitmap.CompressFormat.PNG,100,it)) }
                return walk(host.semanticsOwner.rootSemanticsNode)
            }
            fun List<SemanticsNode>.text(label: String) = single { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text==label }==true
            }
            // Hold the same page-store lock as the scanner so its pending frame is deterministic.
            val (bar,caption) = runBlocking {
                var pending = emptyList<SemanticsNode>()
                app.store.editPages(app.store.generation,doc.book.id,false) {
                    visible = true
                    pending = controls("scan")
                }
                pending.single { SemanticsProperties.ProgressBarRangeInfo in it.config }.boundsInRoot to
                    pending.text("正在整理批注页…").boundsInRoot
            }
            await { doc.annotations.error!=null }
            val failed = controls("error")
            val error = failed.text("有页面损坏，未能核实批注").boundsInRoot
            val retry = failed.text("重试读取批注")
            assertTrue(SemanticsActions.OnClick in retry.config)
            val button = retry.boundsInRoot
            println("ExportOptions bar=$bar caption=$caption error=$error retry=$button")
            assertTrue(listOf(bar,caption,error,button).all { it.width>0 && it.height>0 })
            assertTrue("progress obscures caption",bar.bottom<=caption.top)
            assertTrue("retry obscures error",error.bottom<=button.top)
            page.writeBytes(PageCodec.encode(model.active!!.scene))
            ui.click("重试读取批注")
            await { doc.annotations.ready }
            ui.idle()
            ui.label("暂无书签或批注，可先标记页面")
        }
    }

    @Test fun rangeDialogRejectsBadInputGuardsShortcutsAndFreezesEachLaunchIndependently() {
        val m = note(8)
        val doc = m.document!!
        val mask = TapeElement("t",Bounds(40f,60f,460f,100f),-1,0,revealed=true)
        val runs = mutableListOf<ExportRequest>()
        ComposePanel { MoreTools(m,m.book!!,{ runs.add(it) },m.life::finishInput) }.use { ui ->
            fun open() {
                ui.click("更多")
                ui.click("导出")
                await { doc.annotations.ready }
                ui.idle()
                ui.label("导出配置")
                assertTrue(ui.label("全部页面 · 8 页")[SemanticsProperties.Selected])
            }
            open()
            val noMarks = ui.label("仅书签与有批注的页面 · 0 页")
            assertTrue(SemanticsProperties.Disabled in noMarks)
            ui.label("暂无书签或批注，可先标记页面")
            m.edit { add(mask) }
            ui.idle()
            ui.click("仅书签与有批注的页面 · 1 页")
            m.edit { undo() }
            ui.idle()
            assertTrue(SemanticsProperties.Disabled in ui.label(Output.VECTOR.label))
            m.edit { redo() }
            m.toggleBookmark()
            ready()
            ui.idle()
            ui.label("仅书签与有批注的页面 · 1 页")
            ui.click(Output.VECTOR.label)
            assertFalse(m.rich!!.exportPicker)
            val union = runs.single()
            assertFalse(union.keepTape)
            assertEquals(listOf(m.pages.last()),union.rows(doc))
            m.toggleBookmark()
            ready()
            m.edit { undo() }
            assertEquals(listOf(m.pages.last()),union.rows(doc))
            open()
            ui.click("自定义页码范围")
            assertTrue(m.rich!!.exportPicker)
            for (event in listOf(KeyEvent(ACTION_DOWN,KEYCODE_1),KeyEvent(ACTION_DOWN,KEYCODE_DPAD_LEFT),
                KeyEvent(ACTION_DOWN,KEYCODE_PAGE_UP),KeyEvent(ACTION_DOWN,KEYCODE_DEL),
                KeyEvent(0,0,ACTION_DOWN,KEYCODE_Z,0,META_CTRL_ON))) {
                assertFalse(m.shortcut(event,false))
            }
            for (bad in listOf("","0","9","3-1","12a",",2","1，，2","1-")) {
                ui.type(bad)
                assertTrue(bad,SemanticsProperties.Disabled in ui.label(Output.VECTOR.label))
            }
            ui.type("5-2")
            ui.label("起始页不能大于结束页（5-2）")
            ui.type("8, 2-4，2 3")
            ui.label("共 4 页，按文档顺序导出")
            ui.click("保留复习遮挡胶带（导出挖空卷）")
            ui.record("export-custom")
            ui.click(Output.VECTOR.label)
            assertEquals(2,runs.size)
            val request = runs.last()
            assertTrue(request.keepTape)
            assertEquals(listOf(2,3,4,8),request.rows(doc).map { it.pageIndex+1 })
            val raw = ByteArrayOutputStream()
            ObjectOutputStream(raw).use { it.writeObject(request) }
            val restored = ObjectInputStream(raw.toByteArray().inputStream()).use { it.readObject() as ExportRequest }
            assertEquals(request,restored)
            open()
            ui.click(Output.VECTOR.label)
            assertNull(runs.last().subset)
            assertFalse(runs.last().keepTape)
            assertEquals(m.pages,runs.last().rows(doc))
            m.movePage(0,1)
            ready()
            val error = runCatching { restored.rows(doc) }.exceptionOrNull()
            assertTrue(error is IllegalStateException && error.message!!.contains("页序已变更"))
        }
    }
}
