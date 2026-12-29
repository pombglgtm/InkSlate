package com.inkslate.notes

import android.content.Context
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.inkslate.canvas.*
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = InkApplication::class)
class ColorPreferenceTest {
    private val prefs get() = RuntimeEnvironment.getApplication()
        .getSharedPreferences("pens", Context.MODE_PRIVATE)

    @Test fun addSelectRemoveAndReloadDoNotEvictFavoritesOrOtherColors() {
        val favorite = "BALLPOINT|-16100284|3.5"
        prefs.edit().putStringSet("favorites", setOf(favorite)).apply()
        val custom = List(24) { 0xff110012.toInt() + it * 256 }
        InkPalette(prefs).use { first ->
            assertTrue(first.custom.isEmpty())
            assertEquals(SwatchResult.EXISTING, first.add(builtInInks.first().color))
            assertTrue(first.custom.isEmpty())
            custom.forEach { assertEquals(SwatchResult.ADDED, first.add(it)) }
            assertEquals(custom, first.custom)
            assertEquals(SwatchResult.EXISTING, first.add(custom.first()))
            assertEquals(SwatchResult.FULL, first.add(0xff001199.toInt()))
            assertEquals(custom, first.custom)
            InkPalette(prefs).use { second ->
                assertEquals(custom, second.custom)
                second.remove(custom[7])
                assertEquals(custom - custom[7], first.custom)
                assertEquals(SwatchResult.ADDED, first.add(0xff001199.toInt()))
                assertEquals(0xff001199.toInt(), second.custom.last())
            }
        }
        InkPalette(prefs).use { reopened ->
            assertEquals((custom - custom[7]) + 0xff001199.toInt(), reopened.custom)
            reopened.remove(-1)
            assertEquals(24, reopened.custom.size)
        }
        assertEquals(setOf(favorite), prefs.getStringSet("favorites", emptySet()))
    }

    @Test fun malformedAndDuplicatePreferencesDoNotBecomeColors() {
        prefs.edit().putString("customInkColors", "#Aa1177,broken,#AA1177,#18243A,#000001,#-22222").apply()
        InkPalette(prefs).use { colors ->
            assertEquals(listOf(0xffaa1177.toInt(), 0xff000001.toInt()), colors.custom)
            assertThrows(IllegalArgumentException::class.java) { colors.add(0x123456) }
        }
    }

    @Test fun savedCustomPensSurvivePaletteDeletionAndOpeningANewEditor() {
        val app = RuntimeEnvironment.getApplication() as InkApplication
        val factory = ViewModelProvider.AndroidViewModelFactory(app)
        val store = ViewModelStore()
        val color = requireNotNull(parseRgb("#AC126B"))
        val favorites = listOf(BrushType.FOUNTAIN_PEN, BrushType.BALLPOINT, BrushType.HIGHLIGHTER)
            .map { Preset(it, color, 4.5f) }
        try {
            val first = ViewModelProvider(store, factory)[NotebookModel::class.java]
            assertEquals(SwatchResult.ADDED, first.palette.add(color))
            first.setTools(PenBox(favorites = favorites + favorites.first()))
            first.palette.remove(color)
            store.clear()
            val second = ViewModelProvider(store, factory)[NotebookModel::class.java]
            second.create("Sample", PaperSize.A4, 840f, 1188f, PageTemplate.BLANK)
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            while (second.active == null && System.nanoTime() < end) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.yield()
            }
            assertTrue(second.palette.custom.isEmpty())
            val reloaded = requireNotNull(second.active).tools.favorites
            assertEquals(3, reloaded.size)
            assertEquals(favorites.toSet(), reloaded.toSet())
        } finally {
            store.clear()
            app.library.close()
        }
    }
}
