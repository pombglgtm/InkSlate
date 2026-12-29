package com.inkslate.notes

import android.graphics.Paint
import android.os.Looper
import android.view.MotionEvent.*
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.inkslate.canvas.PageTemplate
import com.inkslate.canvas.PaperSize
import java.util.concurrent.TimeUnit
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = InkApplication::class)
class HoverFeedbackTest {
    private val app get() = RuntimeEnvironment.getApplication() as InkApplication
    private val store = ViewModelStore()
    private lateinit var model: NotebookModel

    @Before fun open() {
        model = ViewModelProvider(store, ViewModelProvider.AndroidViewModelFactory(app))[NotebookModel::class.java]
        model.create("Hover", PaperSize.A4, 600f, 800f, PageTemplate.BLANK)
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (model.busy || model.active == null) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.nanoTime() >= end) fail("Timed out creating a test notebook")
            Thread.yield()
        }
    }

    @After fun close() {
        store.clear()
        app.library.close()
    }

    private fun InkViewHarness.rings() = view.rings()

    @Test fun hoverDefaultsToInvisibleOnBothEnterAndMove() {
        InkViewHarness(model).use { h ->
            h.event(1000, ACTION_HOVER_ENTER, true, 120f to 221f)
            assertTrue("no hover overlay before opt-in", h.rings().isEmpty())
            h.event(1080, ACTION_HOVER_MOVE, true, 152f to 200f)
            assertTrue(h.rings().isEmpty())
        }
    }

    @Test fun hiddenHoverStillFeedsPalmGuardAndBlocksTouchUntilANewDownAfterCooldown() {
        InkViewHarness(model).use { h ->
            val initial = requireNotNull(model.active).viewport
            h.event(1000, ACTION_HOVER_ENTER, true, 122f to 200f)
            h.pinch(1600)
            assertEquals("hoverActive must outlive the 350 ms cooldown", initial, model.active?.viewport)
            h.event(1800, ACTION_HOVER_EXIT, true, 122f to 200f)
            h.pinch(2149)
            assertEquals("exit at 1800 must suppress the whole stream started at 2149", initial, model.active?.viewport)
            h.event(2400, ACTION_HOVER_MOVE, true, 138f to 202f)
            h.pinch(2950)
            assertEquals("MOVE alone must restore PalmGuard.hover", initial, model.active?.viewport)
            h.event(3100, ACTION_HOVER_EXIT, true, 138f to 202f)
            h.pinch(3450)
            assertTrue("new stream at 350 ms must be accepted", model.active!!.viewport.scale > 2f * initial.scale)
        }
    }

    @Test fun enabledRingFollowsTheTipAndClearsOnExitPenDownAndWindowLoss() {
        model.settings.changeHover(true)
        InkViewHarness(model).use { h ->
            val density = h.view.resources.displayMetrics.density
            val expected = Ring(112f, 207f, 3f * density, 0xff3689ef.toInt(), Paint.Style.STROKE)
            h.event(1000, ACTION_HOVER_ENTER, true, 112f to 207f)
            assertEquals(expected, h.rings().single())
            h.event(1020, ACTION_HOVER_MOVE, true, 142f to 212f)
            assertEquals(expected.copy(x = 142f, y = 212f), h.rings().single())
            h.event(1040, ACTION_HOVER_EXIT, true, 142f to 212f)
            assertTrue(h.rings().isEmpty())
            h.event(1100, ACTION_HOVER_ENTER, true, 112f to 207f)
            assertEquals(expected, h.rings().single())
            h.event(1120, ACTION_DOWN, true, 112f to 207f)
            assertTrue(h.rings().isEmpty())
            h.event(1140, ACTION_UP, true, 115f to 210f)
            assertEquals(1, model.active!!.scene.elements.size)
            h.event(1200, ACTION_HOVER_ENTER, true, 112f to 207f)
            assertEquals(expected, h.rings().single())
            h.view.onWindowFocusChanged(false)
            assertTrue(h.rings().isEmpty())
            h.view.onWindowFocusChanged(true)
            assertTrue(h.rings().isEmpty())
        }
    }

    @Test fun togglingOffClearsImmediatelyWithoutARevisionAndNeverDisablesPalmRejection() {
        InkViewHarness(model).use { h ->
            val revision = model.revision
            val initial = requireNotNull(model.active).viewport
            fun toggle(enabled: Boolean) {
                model.settings.changeHover(enabled)
                h.view.update(revision, model.dark, model.settings.showHover)
            }
            toggle(true)
            h.event(1000, ACTION_HOVER_MOVE, true, 156f to 214f)
            assertEquals(1, h.rings().size)
            toggle(false)
            assertTrue(h.rings().isEmpty())
            toggle(true)
            assertTrue("a toggle must not revive stale coordinates", h.rings().isEmpty())
            toggle(false)
            h.pinch(1700)
            assertEquals("disabling the circle must not reset hoverActive", initial, model.active?.viewport)
            h.event(1900, ACTION_HOVER_MOVE, true, 164f to 222f)
            assertTrue(h.rings().isEmpty())
            h.event(1950, ACTION_HOVER_EXIT, true, 164f to 222f)
            h.pinch(2300)
            assertTrue(model.active!!.viewport.scale > 2f * initial.scale)
            assertEquals(revision, model.revision)
        }
    }

    @Test fun aPenDownDuringABusyActionAlsoClearsTheOverlay() {
        model.settings.changeHover(true)
        InkViewHarness(model).use { h ->
            h.event(1000, ACTION_HOVER_ENTER, true, 112f to 207f)
            assertEquals(1, h.rings().size)
            model.rename(requireNotNull(model.book).id, "Renamed", false)
            assertTrue(model.busy)
            h.event(1040, ACTION_DOWN, true, 112f to 207f)
            assertTrue(h.rings().isEmpty())
            assertTrue(model.active!!.scene.elements.isEmpty())
        }
    }
}
