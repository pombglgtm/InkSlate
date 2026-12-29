package com.inkslate.notes

import android.content.Context
import android.os.Looper
import android.view.MotionEvent.ACTION_HOVER_MOVE
import androidx.compose.ui.semantics.*
import androidx.compose.ui.state.ToggleableState
import androidx.core.content.edit
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.inkslate.canvas.PageTemplate
import com.inkslate.canvas.PaperSize
import com.inkslate.pdf.PdfQuality
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = InkApplication::class, qualifiers = "w320dp-h600dp")
class InkSettingsTest {
    private val app get() = RuntimeEnvironment.getApplication() as InkApplication
    private val prefs get() = app.getSharedPreferences("pens", Context.MODE_PRIVATE)

    @Test fun pdfQualityDefaultsToHighPersistsAndTracksAnotherWindowWithoutChangingPalmPreferences() {
        InkSettings(prefs).use { first ->
            assertEquals(PdfQuality.HIGH,first.pdfQuality)
            assertFalse(first.showHover)
            InkSettings(prefs).use { second ->
                first.changeQuality(PdfQuality.ULTRA)
                assertEquals("ULTRA",prefs.getString("pdfQuality",null))
                assertEquals(PdfQuality.ULTRA,second.pdfQuality)
                assertFalse(second.showHover)
                second.changeHover(true)
                assertEquals(PdfQuality.ULTRA,first.pdfQuality)
            }
        }
        InkSettings(prefs).use { reopened ->
            assertEquals(PdfQuality.ULTRA,reopened.pdfQuality)
            reopened.changeQuality(PdfQuality.STANDARD)
            assertTrue(reopened.showHover)
            prefs.edit { putInt("pdfQuality",92) }
            assertEquals(PdfQuality.HIGH,reopened.pdfQuality)
            prefs.edit { putString("pdfQuality","unknown") }
            assertEquals(PdfQuality.HIGH,reopened.pdfQuality)
        }
    }

    @Test fun shelfAndEditorRadioButtonsShareAllThreeQualityLevels() {
        val store = ViewModelStore()
        fun ComposePanel.chosen(label: String) {
            label("PDF 渲染清晰度")
            for (item in listOf("标准","高清","超清")) {
                assertEquals(item == label, label(item)[SemanticsProperties.Selected])
            }
        }
        try {
            val model = ViewModelProvider(store, ViewModelProvider.AndroidViewModelFactory(app))[NotebookModel::class.java]
            ComposePanel { Shelf(model) }.use { shelf ->
                shelf.click("设置")
                shelf.chosen("高清")
                shelf.click("超清")
                shelf.chosen("超清")
                shelf.click("完成")
            }
            model.create("Paper",PaperSize.A4,595f,842f,PageTemplate.BLANK)
            val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            while (model.busy || model.active == null) {
                shadowOf(Looper.getMainLooper()).idle()
                if (System.nanoTime() >= limit) fail("opening the editor")
            }
            val life = EditorLifecycle()
            ComposePanel { Editor(model,requireNotNull(model.book),life) {} }.use { editor ->
                editor.click("设置")
                editor.chosen("超清")
                editor.click("标准")
                editor.chosen("标准")
                assertFalse(model.settings.showHover)
                editor.click("完成")
            }
            InkSettings(prefs).use { assertEquals(PdfQuality.STANDARD,it.pdfQuality) }
        } finally {
            store.clear()
            app.library.close()
        }
    }

    @Test fun defaultIsOffAndChangesPersistAcrossWindowsAndPreferenceReloads() {
        InkSettings(prefs).use { a ->
            assertFalse(a.showHover)
            InkSettings(prefs).use { b ->
                a.changeHover(true)
                assertTrue(b.showHover)
                assertTrue(prefs.getBoolean("showStylusHover", false))
            }
            InkSettings(prefs).use { next ->
                assertTrue(next.showHover)
                next.changeHover(false)
                assertFalse(a.showHover)
            }
            assertFalse(prefs.getBoolean("showStylusHover", true))
            InkSettings(prefs).use { assertFalse(it.showHover) }
            prefs.edit { putString("showStylusHover", "invalid") }
            assertFalse(a.showHover)
            InkSettings(prefs).use { assertFalse(it.showHover) }
        }
    }

    private fun ComposePanel.changeSwitch(before: ToggleableState, after: ToggleableState) {
        click("设置")
        label("手写笔悬停提示")
        label("在笔尖显示蓝色小圈。关闭后仍会防误触。")
        fun control() = find { it.getOrNull(SemanticsProperties.Role) == Role.Switch &&
            SemanticsActions.OnClick in it }
        assertEquals(before, control()[SemanticsProperties.ToggleableState])
        edit { control()[SemanticsActions.OnClick].action!!() }
        assertEquals(after, control()[SemanticsProperties.ToggleableState])
        click("完成")
    }

    @Test fun shelfAndEditorOfferTheSameSwitchAndKeepImportAvailableAtNarrowWidth() {
        val store = ViewModelStore()
        try {
            val model = ViewModelProvider(store, ViewModelProvider.AndroidViewModelFactory(app))[NotebookModel::class.java]
            ComposePanel { Shelf(model) }.use {
                it.label("导入 PDF")
                it.label("切换护眼模式")
                it.changeSwitch(ToggleableState.Off, ToggleableState.On)
                assertTrue(model.settings.showHover)
            }
            model.create("Settings", PaperSize.A4, 600f, 800f, PageTemplate.BLANK)
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            while (model.busy || model.active == null) {
                shadowOf(Looper.getMainLooper()).idle()
                if (System.nanoTime() >= end) fail("Timed out preparing an editor")
                Thread.yield()
            }
            val life = EditorLifecycle()
            ComposePanel { Editor(model, requireNotNull(model.book), life) {} }.use {
                it.label("页面与目录")
                val view = it.inkView()
                view.sendPointer(1000, ACTION_HOVER_MOVE, true, 84f to 100f)
                assertEquals(1, view.rings().size)
                // A preference change from a second window must clear the current AndroidView,
                // even when no lifecycle, focus, tool or scene events occur here.
                InkSettings(prefs).use { other ->
                    it.edit { other.changeHover(false); true }
                    assertTrue(view.rings().isEmpty())
                    it.edit { other.changeHover(true); true }
                    assertTrue(view.rings().isEmpty())
                    view.sendPointer(1120, ACTION_HOVER_MOVE, true, 86f to 102f)
                    assertEquals(1, view.rings().size)
                }
                it.changeSwitch(ToggleableState.On, ToggleableState.Off)
                assertFalse(model.settings.showHover)
                assertSame(view, it.inkView())
                view.sendPointer(1280, ACTION_HOVER_MOVE, true, 92f to 106f)
                assertTrue(view.rings().isEmpty())
            }
            InkSettings(prefs).use { assertFalse(it.showHover) }
        } finally {
            store.clear()
            app.library.close()
        }
    }
}
