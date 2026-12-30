package com.inkslate.notes

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Insets
import android.os.Looper
import android.view.KeyEvent
import android.view.KeyEvent.*
import android.view.WindowInsets
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.core.view.descendants
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.inkslate.canvas.*
import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33],application=InkApplication::class,qualifiers="w420dp-h840dp-mdpi")
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StudyPanelTest {
    private val app get() = RuntimeEnvironment.getApplication() as InkApplication
    private val store = ViewModelStore()
    private val home by lazy {
        ViewModelProvider(store,ViewModelProvider.AndroidViewModelFactory(app))[NotebookModel::class.java]
    }
    private fun note(board: Boolean=false): NotebookModel {
        home.create("Study",PaperSize.A4,600f,800f,PageTemplate.BLANK,infinite=board)
        val until=System.nanoTime()+TimeUnit.SECONDS.toNanos(10)
        while (home.busy || home.desk?.current?.busy==true || (home.desk?.current ?: home).active==null) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.nanoTime()>until) fail("timeout "+home.notice)
            Thread.yield()
        }
        return home.desk?.current ?: home
    }
    @After fun close() { store.clear(); app.library.close() }

    private val ComposePanel.host get() = root.descendants.filterIsInstance<ViewRootForTest>().first()
    private fun ComposePanel.nodes(): List<SemanticsNode> {
        host.measureAndLayoutForTest()
        host.updateSemanticsForTest()
        fun all(n: SemanticsNode): List<SemanticsNode> = listOf(n)+n.children.flatMap(::all)
        return all(host.semanticsOwner.rootSemanticsNode)
    }

    private fun ComposePanel.record(label: String) {
        val view=host.view
        val pixels=Bitmap.createBitmap(view.width,view.height,Bitmap.Config.ARGB_8888)
        view.draw(Canvas(pixels))
        val folder=File("../build/reports/polish-w2/samples/compose").also { it.mkdirs() }
        folder.resolve("$label.png").outputStream().use { assertTrue(pixels.compress(Bitmap.CompressFormat.PNG,100,it)) }
    }

    private fun ComposePanel.field()=find { SemanticsActions.SetText in it }
    private fun ComposePanel.type(value: String)=edit {
        field()[SemanticsActions.SetText].action!!(AnnotatedString(value))
    }
    private fun ComposePanel.select(start: Int,end: Int) = edit {
        field()[SemanticsActions.SetSelection].action!!(start,end,false)
    }
    private fun ComposePanel.value()=field()[SemanticsProperties.EditableText].text
    private fun ComposePanel.font(size: Float) = edit {
        label("字号调节")[SemanticsActions.SetProgress].action!!(size)
    }

    @Test fun singlePageStillAcceptsOneAndHasNoSliderOrEmptyInterval() {
        val model=note()
        ComposePanel { Editor(model,model.book!!,model.life) {} }.use { ui ->
            ui.click("1 / 1")
            ui.label("第 1 / 1 页")
            assertTrue(runCatching { ui.label("快速定位页码") }.isFailure)
            ui.type("2")
            ui.click("跳转")
            ui.label("请输入 1 到 1 之间的页码")
            assertEquals(0,model.completedJumps)
            ui.type("1")
            ui.click("跳转")
            ui.idle()
            assertFalse(model.rich!!.pagePicker)
            assertEquals(0,model.index)
        }
    }

    @Test fun infiniteCanvasDoesNotOfferPageNavigation() {
        val model=note(board=true)
        ComposePanel { Editor(model,model.book!!,model.life) {} }.use { ui ->
            ui.label("回原点")
            assertTrue(runCatching { ui.label("1 / 1") }.isFailure)
            assertFalse(model.rich!!.pagePicker)
        }
    }

    @Test fun markdownTransformsRealSelectionsAndKeepsTheCaretInsideNewTemplates() {
        val original=TextFieldValue("前😀后",TextRange(3,1))
        for (mode in MarkdownInsert.entries) {
            val template=mode.apply(TextFieldValue(""))
            assertEquals(mode.placeholder,template.text.substring(template.selection.min,template.selection.max))
            assertTrue(Markdown.parse(template.text).single().runs.single().text==mode.placeholder)
        }
        val bold=MarkdownInsert.BOLD.apply(original)
        assertEquals("前**😀**后",bold.text)
        assertEquals(TextRange(3,5),bold.selection)
        assertEquals(bold,MarkdownInsert.BOLD.apply(original.copy(selection=TextRange(2,3))))
        assertEquals(bold,MarkdownInsert.BOLD.apply(original.copy(selection=TextRange(1,2))))
        assertEquals("前😀**重点**后",MarkdownInsert.BOLD.apply(original.copy(selection=TextRange(2))).text)
        val italic=MarkdownInsert.ITALIC.apply(original)
        assertEquals("前*😀*后",italic.text)
        assertEquals(TextRange(2,4),italic.selection)
        val multiline=TextFieldValue("a\nb\nc",TextRange(0,4))
        assertEquals("- [ ] a\n- [ ] b\nc",MarkdownInsert.TASK.apply(multiline).text)
        val task=TextFieldValue("- [x] done\nnext",TextRange(10))
        val heading=MarkdownInsert.HEADING.apply(task)
        assertEquals("# done\nnext",heading.text)
        assertEquals(TextRange(6),heading.selection)
    }

    @Test fun focusedEditorKeepsKeysAndSavesOneAtomicStyleCommandWithUtf16Guard() {
        val model=note()
        val pane=model.active!!
        val initial=TextElement("id",Bounds(35f,70f,430f,360f),0xff112233.toInt(),0,"Study",rotation=.3f)
        pane.add(initial)
        model.beginText(pane,initial.frame.center,initial)
        val original=pane.scene
        val tools=pane.tools
        val commands=mutableListOf<Int>()
        ComposePanel {
            Surface(Modifier.fillMaxSize().onPreviewKeyEvent {
                model.shortcut(it.nativeKeyEvent,false).also { taken ->
                    if (taken) commands += it.nativeKeyEvent.keyCode
                }
            }) { Editor(model,model.book!!,model.life) {} }
        }.use { ui ->
            assertTrue(ShadowDialog.getLatestDialog()?.isShowing!=true)
            ui.windowFocus(true)
            ui.edit { ui.field()[SemanticsActions.OnClick].action!!() }
            assertEquals(true,ui.field()[SemanticsProperties.Focused])
            for (key in listOf(KEYCODE_DEL,KEYCODE_ENTER,KEYCODE_DPAD_LEFT,KEYCODE_DPAD_RIGHT,
                KEYCODE_DPAD_UP,KEYCODE_DPAD_DOWN,KEYCODE_Z,KEYCODE_Y,KEYCODE_P,KEYCODE_B,KEYCODE_H,
                KEYCODE_D,KEYCODE_L,KEYCODE_1,KEYCODE_2,KEYCODE_3,KEYCODE_4,KEYCODE_5)) {
                for (meta in listOf(0,META_CTRL_ON)) {
                    for (action in listOf(ACTION_DOWN,ACTION_UP)) {
                        val event=KeyEvent(100,100,action,key,0,meta)
                        assertFalse(model.shortcut(event,false))
                        ui.host.view.dispatchKeyEvent(event)
                    }
                }
            }
            ui.idle()
            assertTrue(commands.isEmpty())
            assertSame(original,pane.scene)
            assertEquals(tools,pane.tools)
            assertEquals(0,model.completedJumps)
            ui.type("Review")
            ui.select(0,6)
            ui.click("加粗")
            assertEquals("**Review**",ui.value())
            ui.type("Read")
            ui.select(0,4)
            ui.click("斜体")
            assertEquals("*Read*",ui.value())
            ui.type("读书\n复习")
            ui.select(0,5)
            ui.click("列表")
            assertEquals("- 读书\n- 复习",ui.value())
            ui.select(0,ui.value().length)
            ui.click("待办")
            assertEquals("- [ ] 读书\n- [ ] 复习",ui.value())
            ui.select(0,8)
            ui.click("# 标题")
            assertEquals("# 读书\n- [ ] 复习",ui.value())
            ui.click("A+")
            ui.label("字号  21")
            ui.click("A-")
            ui.label("字号  20")
            ui.font(144f)
            assertTrue(SemanticsProperties.Disabled in ui.label("A+"))
            ui.font(6f)
            assertTrue(SemanticsProperties.Disabled in ui.label("A-"))
            ui.font(32f)
            ui.click("居中")
            ui.click("右对齐")
            ui.click("边框")
            ui.click("底色 · 浅黄")
            ui.click("文字颜色")
            ui.click("朱红 #C63D48")
            ui.click("预览文本")
            ui.label("返回输入")
            ui.click("返回输入")
            assertEquals("# 读书\n- [ ] 复习",ui.value())
            assertSame(original,pane.scene)
            val limit="a".repeat(32766)+"😀"
            ui.type(limit)
            ui.select(0,2)
            ui.click("加粗")
            ui.label("内容过长，本次输入未加入。请分成多个文本框。")
            assertEquals(limit,ui.value())
            model.saveText(initial.copy(markdownText=limit+"!"))
            assertSame(original,pane.scene)
            ui.type("复习")
            ui.select(0,2)
            ui.click("待办")
            ui.click("保存文本")
            assertNull(model.rich!!.draft)
        }
        val expected=initial.copy(markdownText="- [ ] 复习",fontSize=32f,
            colorArgb=0xffc63d48.toInt(),alignment=TextAlignment.RIGHT,fill=NoteFill.BUTTER,border=true)
        assertEquals(expected,pane.selectedBox())
        pane.undo()
        assertEquals(original,pane.scene)
        pane.redo()
        assertEquals(expected,pane.element(initial.id))
        assertTrue(model.shortcut(KeyEvent(ACTION_DOWN,KEYCODE_H),false))
        assertEquals(BrushType.HIGHLIGHTER,pane.tools.preset.brush)
    }

    private fun geometry(side: Boolean,keyboard: Int,paired: Boolean) {
        val space=if (paired) Workspace(home) else null
        val first=note()
        val second=if (paired) note() else first
        val model=if (side) first else second
        if (space!=null) {
            space.toggle()
            val until=System.nanoTime()+TimeUnit.SECONDS.toNanos(10)
            while (home.busy || space.visible.any { it.busy || it.active==null }) {
                shadowOf(Looper.getMainLooper()).idle()
                if (System.nanoTime()>until) fail("timeout opening second pane")
                Thread.yield()
            }
            space.focus(model)
            assertTrue(space.paired)
            if (side) assertEquals(space.right,model.book!!.id)
        }
        val pane=model.active!!
        model.beginText(pane,Vec2(40f,80f))
        ComposePanel { Surface(Modifier.fillMaxSize()) { Editor(model,model.book!!,model.life) {} } }.use { ui ->
            assertEquals(if (paired) 2 else 1,ui.inkViews().size)
            assertTrue(ShadowDialog.getLatestDialog()?.isShowing!=true)
            ui.type("# 复习笔记\n- [x] **重点**\n- [ ] 阅读课件")
            ui.click("底色 · 薄荷")
            ui.click("居中")
            ui.click("边框")
            val window=ui.host.view
            fun checkBounds(bottom: Float) {
                val all=ui.nodes()
                val editor=all.single { SemanticsActions.SetText in it.config }.boundsInRoot
                val save=all.single {
                    it.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text=="保存文本" }==true
                }.touchBoundsInRoot
                val panel=all.first { it.config.getOrNull(SemanticsProperties.PaneTitle)=="文本框编辑" }.boundsInRoot
                println("window="+window.width+"x"+window.height+" IME top="+bottom+
                    " panel="+panel+" field="+editor+" save="+save)
                assertTrue(editor.width>200f && editor.height>=56f)
                assertTrue(save.width>=48f && save.height>=40f)
                assertTrue(editor.bottom<=bottom && save.bottom<=bottom && panel.bottom<=bottom)
                when {
                    side && paired -> assertTrue(panel.right<window.width*.5f)
                    side -> assertTrue(panel.left>window.width*.5f)
                    else -> assertTrue(panel.top>=bottom*.18f)
                }
            }
            checkBounds(window.height.toFloat())
            val sample=when {
                window.width==560 -> "panel-short"
                !side -> "panel-split"
                paired -> "panel-right-pane"
                else -> "panel-side"
            }
            ui.record(sample)
            val ime=WindowInsets.Builder().setInsets(WindowInsets.Type.ime(),Insets.of(0,0,0,keyboard))
                .setVisible(WindowInsets.Type.ime(),true).build()
            window.dispatchApplyWindowInsets(ime)
            ui.idle()
            checkBounds((window.height-keyboard).toFloat())
            ui.record("$sample-ime")
            assertEquals("# 复习笔记\n- [x] **重点**\n- [ ] 阅读课件",ui.value())
            ui.click("取消")
            assertNull(model.rich!!.draft)
            assertTrue(pane.scene.elements.isEmpty())
        }
    }

    @Test fun portraitSplitLeavesCanvasAboveTheFieldEvenWithKeyboard() = geometry(false,365,true)
    @Test @Config(qualifiers="w1024dp-h620dp-land-mdpi")
    fun landscapeDockLeavesCanvasBesideTheFieldEvenWithKeyboard() = geometry(true,330,false)
    @Test @Config(qualifiers="w1024dp-h620dp-land-mdpi")
    fun landscapeRightPaneMovesThePanelToTheLeftOfTheEditedSheet() = geometry(true,330,true)
    @Test @Config(qualifiers="w560dp-h360dp-land-mdpi")
    fun shortSplitWindowKeepsATextLineAndCanvasWhenImeLeavesOnly148Dp() = geometry(true,212,true)
}
