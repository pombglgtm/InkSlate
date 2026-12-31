package com.inkslate.notes

import android.graphics.Bitmap
import android.os.Looper
import androidx.compose.ui.semantics.*
import androidx.compose.ui.state.ToggleableState
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.inkslate.canvas.*
import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33],application=InkApplication::class,qualifiers="w360dp-h680dp")
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SmartInkUiTest {
    private val app get() = RuntimeEnvironment.getApplication() as InkApplication
    private val store = ViewModelStore()
    private val model by lazy {
        ViewModelProvider(store,ViewModelProvider.AndroidViewModelFactory(app))[NotebookModel::class.java]
    }
    private val requested = mutableListOf<ExportRequest>()
    private val option = "保留复习遮挡胶带（导出挖空卷）"
    private fun editor(board: Boolean=false): ComposePanel {
        model.create("复习笔记",PaperSize.A4,600f,800f,PageTemplate.BLANK,infinite=board)
        val end = System.nanoTime()+TimeUnit.SECONDS.toNanos(10)
        while (model.busy || model.active == null) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.nanoTime() >= end) fail("open failed: "+model.notice)
            Thread.yield()
        }
        return ComposePanel { Editor(model,model.book!!,model.life) { requested.add(it) } }
    }
    private fun save(name: String,bmp: Bitmap) {
        val dir = File("../build/reports/v1.1-wave-b/samples/ui").apply { mkdirs() }
        dir.resolve(name+".png").outputStream().use { assertTrue(bmp.compress(Bitmap.CompressFormat.PNG,100,it)) }
        var filled = 0
        for (x in 0 until bmp.width step 4) for (y in 0 until bmp.height step 4)
            if (bmp.getPixel(x,y) ushr 24 > 0) filled++
        println("$name ${bmp.width} x ${bmp.height} visible=$filled")
        assertTrue("$name must contain actual window content",filled>bmp.width*bmp.height/160)
    }
    private fun ComposePanel.menuPress(text: String) = edit { popup(text)[SemanticsActions.OnClick].action!!() }

    @After fun clear() { store.clear(); app.library.close() }

    @Test fun narrowToolboxAndSettingsControlTheEffectivePresets() {
        editor().use { ui ->
            ui.click("压感钢笔")
            ui.click("颜色与粗细")
            assertTrue(ui.label("轻度")[SemanticsProperties.Selected])
            ui.click("强力")
            assertEquals(2,model.settings.writing.stabilizer)
            ui.click("关闭取色器")
            ui.click("圆珠笔")
            ui.click("颜色与粗细")
            assertTrue(ui.label("强力")[SemanticsProperties.Selected])
            ui.click("关闭取色器")
            ui.click("荧光笔")
            ui.click("颜色与粗细")
            assertEquals(ToggleableState.On,ui.label("荧光笔自动拉直")[SemanticsProperties.ToggleableState])
            save("straight",ui.snapshot())
            ui.click("荧光笔自动拉直")
            assertFalse(model.settings.highlighterStraighten)
            ui.click("关闭取色器")
            ui.click("更多")
            ui.click("设置")
            assertTrue(ui.label("强力")[SemanticsProperties.Selected])
            assertTrue(model.settings.writing.scribbleErase)
            save("writing",ui.snapshot())
            ui.click("涂抹即擦")
            ui.click("轻度")
            ui.click("完成")
            assertFalse(model.settings.writing.scribbleErase)
            assertEquals(1,model.settings.writing.stabilizer)
            ui.click("复习胶带")
            assertEquals(Tool.TAPE,model.active!!.tools.tool)
            ui.click("复习胶带")
            ui.menuPress("宽 46")
            ui.menuPress("胶带颜色 · 紫藤")
            ui.menuPress("斜纹")
            ui.idle()
            ui.popup("斜纹") { save("tape",it) }
            assertEquals(TapePreset(46f,0xffa094dc.toInt(),TapeStyle.STRIPED),model.settings.writing.tape)
            assertEquals(BrushType.HIGHLIGHTER,model.active!!.tools.preset.brush)
        }
    }

    @Test fun pageActionAndExportCheckboxAreScopedToTheCurrentPageAndSingleRequest() {
        editor().use { ui ->
            val pane = model.active!!
            ui.click("更多")
            assertTrue(runCatching { ui.label("全部掀开") }.isFailure)
            assertTrue(runCatching { ui.label("全部盖回") }.isFailure)
            ui.click("关闭菜单")
            model.edit {
                add(TapeElement("one",Bounds(60f,30f,250f,60f),-1,1))
                add(TapeElement("two",Bounds(60f,90f,250f,120f),-1,2,revealed=true))
            }
            ui.idle()
            ui.click("更多")
            ui.click("全部掀开")
            assertTrue(pane.scene.tapes.all { it.revealed })
            ui.click("更多")
            ui.click("全部盖回")
            assertTrue(pane.scene.tapes.none { it.revealed })
            model.edit { undo() }
            assertTrue(pane.scene.tapes.all { it.revealed })
            for (kind in Output.entries) {
                ui.click("更多")
                ui.click("导出")
                assertEquals(ToggleableState.Off,ui.label(option)[SemanticsProperties.ToggleableState])
                ui.click(option)
                if (kind==Output.VECTOR) save("export",ui.snapshot())
                ui.click(kind.label)
                assertEquals(ExportRequest(kind,pane.documentId,pane.pageId,true),requested.last())
                ui.click("更多")
                ui.click("导出")
                assertEquals(ToggleableState.Off,ui.label(option)[SemanticsProperties.ToggleableState])
                ui.click(kind.label)
                assertEquals(ExportRequest(kind,pane.documentId,pane.pageId),requested.last())
            }
            assertEquals(6,requested.size)
            assertTrue(pane.scene.tapes.all { it.revealed })
        }
    }

    @Test fun onlyTapeOnAnInfiniteBoardRequiresExplicitInclusionBeforeThePicker() {
        editor(true).use { ui ->
            model.edit { add(TapeElement("far",Bounds(-510f,-210f,-280f,-180f),-1,0)) }
            ui.idle()
            for (label in listOf("按内容导出 PDF","按内容导出 PNG")) {
                ui.click("更多")
                ui.click("导出")
                val count = requested.size
                ui.click(label)
                assertEquals(count,requested.size)
                assertEquals("画布为空，请先添加内容",model.message)
                model.dismissNotice()
                ui.click("更多")
                ui.click("导出")
                ui.click(option)
                ui.click(label)
                assertEquals(count+1,requested.size)
                assertTrue(requested.last().keepTape)
            }
        }
    }
}
