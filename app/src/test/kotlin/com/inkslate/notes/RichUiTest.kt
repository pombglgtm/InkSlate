package com.inkslate.notes

import android.os.Looper
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.inkslate.canvas.*
import java.util.concurrent.TimeUnit
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33],application=InkApplication::class,qualifiers="w1024dp-h780dp")
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class RichUiTest {
    private val app get() = RuntimeEnvironment.getApplication() as InkApplication
    private val store = ViewModelStore()
    private val model by lazy {
        ViewModelProvider(store,ViewModelProvider.AndroidViewModelFactory(app))[NotebookModel::class.java]
    }
    private fun ComposePanel.type(value: String) = edit {
        find { SemanticsActions.SetText in it }[SemanticsActions.SetText].action!!(AnnotatedString(value))
    }
    private fun await(condition: () -> Boolean) {
        val limit = System.nanoTime()+TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.nanoTime() > limit) fail("timeout ${model.notice}")
            Thread.yield()
        }
    }
    @After fun clear() { store.clear(); app.library.close() }

    @Test fun shelfCreatesBoardAndEditorExposesBackgroundFitHomeAndTrueFullscreenChrome() {
        ComposePanel { Shelf(model) }.use { ui ->
            ui.click("新笔记")
            ui.type("无限草稿")
            ui.click("无限画布")
            ui.click("点阵")
            ui.click("确定")
            await { !model.busy && model.active!=null }
            assertTrue(model.infinite)
            assertEquals("DOTTED",model.pages.single().template)
        }
        val lifecycle = EditorLifecycle()
        ComposePanel { Editor(model,model.book!!,lifecycle) { fail("Empty board cannot export") } }.use { ui ->
            ui.click("回原点")
            ui.click("适配内容")
            ui.label("插入图片")
            for (label in listOf("按内容导出 PDF","按内容导出 PNG")) {
                ui.click("更多")
                assertTrue(runCatching { ui.label("加页") }.isFailure)
                ui.click("导出")
                assertTrue(runCatching { ui.label(Output.STRIP.label) }.isFailure)
                ui.click(label)
                assertEquals("画布为空，请先添加内容",model.message)
                model.dismissNotice()
            }
            ui.click("更多")
            ui.click("设置")
            ui.click("一笔成形")
            ui.click("完成")
            assertFalse(model.settings.holdToShape)
            ui.click("虚线笔")
            assertEquals(BrushType.DASHED,model.active!!.tools.preset.brush)
            ui.click("激光笔")
            assertEquals(BrushType.LASER,model.active!!.tools.preset.brush)
            ui.click("全屏沉浸")
            assertTrue(model.immersive)
            ui.label("退出沉浸")
            assertTrue(runCatching { ui.label("虚线笔") }.isFailure)
            ui.click("退出沉浸")
            assertFalse(model.immersive)
            ui.label("虚线笔")
        }
    }

    @Test fun composeTextDialogUsesPaletteLassoLayerCommandsAndSearchHitNavigation() {
        model.create("Page",PaperSize.A4,600f,800f,PageTemplate.BLANK)
        await { !model.busy && model.active!=null }
        val pane = model.active!!
        val lifecycle = EditorLifecycle()
        ComposePanel { Editor(model,model.book!!,lifecycle) {} }.use { ui ->
            ui.click("插入文本")
            assertTrue(model.rich!!.placingText)
            ui.edit { model.beginText(pane,Vec2(10f,20f)); true }
            ui.type("## 标题\n- [ ] 查找内容")
            ui.click("文字颜色")
            ui.click("海蓝 #225DD4")
            ui.click("保存文本")
            val original = pane.scene.elements.single() as TextElement
            assertEquals(0xff225dd4.toInt(),original.colorArgb)
            assertTrue(original.markdownText.contains("查找内容"))
            ui.click("编辑文本")
            ui.type("第二稿")
            ui.click("保存文本")
            ui.click("复制到剪贴板")
            ui.click("粘贴")
            assertEquals(2,pane.scene.elements.size)
            ui.click("置于底层")
            assertEquals(original.id,pane.scene.renderList().last().id)
            ui.click("上移一层")
            assertEquals(original.id,pane.scene.renderList().first().id)
            ui.click("下移一层")
            ui.click("置于顶层")
            assertEquals(original.id,pane.scene.renderList().first().id)
            ui.click("删除选区")
            assertEquals(1,pane.scene.elements.size)
            ui.click("文档搜索")
            ui.type("第二稿")
            await { ui.idle(); runCatching { ui.label("第 1 页 · 文本框") }.isSuccess }
            ui.click("第 1 页 · 文本框")
            await { model.completedJumps==1 && !model.busy }
            ui.idle()
            ui.label("文档搜索")
        }
    }

    @Test fun dockControlsAdvanceChangeMagnificationAndLeaveOneSurfaceInImmersive() {
        model.create("Dock",PaperSize.A4,600f,800f,PageTemplate.BLANK)
        await { !model.busy && model.active!=null }
        val lifecycle = EditorLifecycle()
        ComposePanel { Editor(model,model.book!!,lifecycle) {} }.use { ui ->
            val main = ui.inkView()
            ui.click("局部放大书写")
            assertTrue(model.rich!!.zoom.enabled)
            ui.click("放大取景内容")
            assertEquals(3.25f,model.rich!!.zoom.factor,0f)
            ui.click("向右步进")
            ui.click("向左步进")
            ui.click("换行")
            ui.click("全屏沉浸")
            assertSame(main,ui.inkView())
            ui.click("退出沉浸")
            ui.click("关闭放大窗")
            assertSame(main,ui.inkView())
            assertFalse(model.rich!!.zoom.enabled)
            assertTrue(model.active!!.scene.elements.isEmpty())
        }
    }

    @Test fun pastingBeyondTheDialogLimitKeepsTheEarlierDraftIntactIncludingEmoji() {
        model.create("Long text",PaperSize.A4,600f,800f,PageTemplate.BLANK)
        await { !model.busy && model.active!=null }
        val pane = model.active!!
        model.beginText(pane,Vec2(50f,30f))
        ComposePanel { model.rich?.draft?.let { TextDialog(model,it) } }.use { ui ->
            ui.type("原文😀")
            ui.type("a".repeat(32767)+"😀")
            ui.label("内容过长，本次输入未加入。请分成多个文本框。")
            assertEquals("原文😀",ui.find { SemanticsActions.SetText in it }[SemanticsProperties.EditableText].text)
            assertTrue(pane.scene.elements.isEmpty())
            ui.type("原文😀已修改")
            ui.click("保存文本")
            assertEquals("原文😀已修改",(pane.scene.elements.single() as TextElement).markdownText)
        }
    }
}
