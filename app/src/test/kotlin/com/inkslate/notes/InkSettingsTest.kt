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
import com.inkslate.canvas.BrushType
import com.inkslate.canvas.Preset
import com.inkslate.canvas.TapeStyle
import com.inkslate.pdf.PdfQuality
import com.inkslate.pdf.PdfNight
import com.inkslate.canvas.Eraser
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

    @Test fun writingLevelsAndScribbleSettingsSurviveRestartAndSyncWithTheOtherPane() {
        InkSettings(prefs).use { a -> InkSettings(prefs).use { b ->
            assertEquals(WritingOptions(),a.writing)
            assertTrue(a.writing.scribbleErase)
            assertEquals(1,b.writing.stabilizer)
            a.changeScribble(false)
            for (level in 0..2) {
                b.changeStabilizer(level)
                assertEquals(level,a.writing.stabilizer)
                assertFalse(b.writing.scribbleErase)
                InkSettings(prefs).use { assertEquals(b.writing,it.writing) }
            }
            prefs.edit { putInt("stabilizer",99); putInt("scribbleErase",1) }
            assertEquals(WritingOptions(),b.writing)
        } }
    }

    @Test fun tapeHasIndependentThreeWidthsFourColorsAndTwoStylesWithInvalidFallback() {
        InkSettings(prefs).use { a -> InkSettings(prefs).use { b ->
            assertEquals(3,TapePreset.widths.distinct().size)
            assertEquals(4,TapePreset.colors.size)
            val pen = a.readPen()
            for (width in TapePreset.widths) for (c in TapePreset.colors.keys) for (style in TapeStyle.entries) {
                val next = TapePreset(width,c,style)
                assertEquals(255,c ushr 24)
                a.changeTape(next)
                assertEquals(next,b.writing.tape)
                InkSettings(prefs).use { assertEquals(next,it.writing.tape) }
                assertEquals(pen,b.readPen())
            }
            prefs.edit { putFloat("tape.width",Float.NaN); putString("tape.style","bad"); putInt("tape.color",0) }
            assertEquals(TapePreset(),a.writing.tape)
        } }
    }

    @Test fun markerStraighteningIsOnByDefaultAndSynchronizedAcrossReaders() {
        InkSettings(prefs).use { a -> InkSettings(prefs).use { b ->
            assertTrue(a.highlighterStraighten)
            a.changeStraighten(false)
            assertFalse(b.highlighterStraighten)
            InkSettings(prefs).use { assertFalse(it.highlighterStraighten) }
            b.changeStraighten(true)
            assertTrue(a.highlighterStraighten)
            prefs.edit { putString("highlighterStraighten","bad") }
            assertTrue(b.highlighterStraighten)
        } }
    }

    @Test fun threeFieldFavoritesSurviveNewMarkerFormatAndCorruptPreferencesFallBackSafely() {
        val legacy = Preset(BrushType.HIGHLIGHTER,-128,13.5f)
        val pen = Preset(BrushType.BALLPOINT,-600,2.5f)
        prefs.edit {
            putStringSet("favorites",setOf("HIGHLIGHTER|-128|13.5","BALLPOINT|-600|2.5","bad","DASHED|-1|NaN"))
            putString("dock","floating")
            putInt("dark",1)
            putString("stylusOnly","false")
            putString("brush.active","UNKNOWN")
            putString("brush.FOUNTAIN_PEN","FOUNTAIN_PEN|-1|9999")
            putFloat("brush.LASER",3f)
        }
        val marker = legacy.copy(markerOpacity=.15f)
        InkSettings(prefs).use {
            val box = it.readPen()
            assertEquals(setOf(legacy,pen),box.favorites.toSet())
            assertEquals(Preset(),box.preset)
            assertEquals(BrushType.LASER.defaultPen(),it.remembered(BrushType.LASER))
            assertTrue(box.stylusOnly)
            assertFalse(it.dark)
            assertEquals(Dock.TOP,it.dock)
            it.savePen(box,box.copy(preset=marker,favorites=box.favorites+marker))
        }
        InkSettings(prefs).use {
            assertEquals(setOf(legacy,pen,marker),it.readPen().favorites.toSet())
            assertEquals(marker,it.readPen().preset)
            assertEquals(.15f,marker.copy(markerOpacity=-5f).quantized().markerOpacity,0f)
            assertEquals(.65f,marker.copy(markerOpacity=9f).quantized().markerOpacity,0f)
            assertEquals(.38f,marker.copy(markerOpacity=Float.NaN).quantized().markerOpacity,0f)
        }
    }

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
                editor.click("更多")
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
        fun control() = label("手写笔悬停提示").also {
            assertEquals(Role.Switch,it[SemanticsProperties.Role])
            assertTrue(SemanticsActions.OnClick in it)
        }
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
                it.click("更多")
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

    @Test fun unknownNightWrongTypesAndNonFiniteEraserPreferencesAlwaysRecover() {
        prefs.edit {
            putString("pdfNight","???")
            putString("highlighterOnly","true")
            putString("eraserRadius","64")
        }
        InkSettings(prefs).use { settings ->
            assertEquals(PdfNight.SMART,settings.pdfNight)
            assertFalse(settings.readPen().highlighterOnly)
            assertEquals(Eraser.MEDIUM,settings.readPen().eraserRadius,0f)
            settings.changePdfNight(PdfNight.DIM)
            assertEquals(PdfNight.DIM,settings.pdfNight)
            prefs.edit { putInt("pdfNight",7) }
            assertEquals(PdfNight.SMART,settings.pdfNight)
            for (bad in listOf(Float.NaN,Float.POSITIVE_INFINITY,Float.NEGATIVE_INFINITY,0f,65f)) {
                prefs.edit { putFloat("eraserRadius",bad) }
                assertEquals(Eraser.MEDIUM,settings.readPen().eraserRadius,0f)
            }
        }
    }
}
