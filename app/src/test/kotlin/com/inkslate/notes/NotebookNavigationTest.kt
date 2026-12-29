package com.inkslate.notes

import android.os.Looper
import android.view.MotionEvent.*
import android.widget.Button
import androidx.core.view.children
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.inkslate.canvas.*
import com.inkslate.storage.*
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = InkApplication::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class NotebookNavigationTest {
    private val app get() = RuntimeEnvironment.getApplication() as InkApplication
    private val store = ViewModelStore()
    private lateinit var model: NotebookModel
    private val doc = DocumentEntity("handwritten", null, "Zoom", "PDF", 600f, 800f, "BLANK", PDF_DOCUMENT)
    private val rows = List(8) { i -> PageEntity("p$i", doc.id, i, 600f, 800f, "BLANK", i) }
    private val folder get() = File(app.filesDir, "documents/${doc.id}")

    private fun await(condition: () -> Boolean) {
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (!condition()) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.nanoTime() > limit) fail("Timed out at page ${model.index}, ${model.notice}")
            Thread.yield()
        }
    }

    @Before fun open() {
        folder.mkdirs()
        PDDocument().use { pdf ->
            repeat(rows.size) { pdf.addPage(PDPage(PDRectangle(600f, 800f))) }
            pdf.documentCatalog.documentOutline = PDDocumentOutline().apply {
                addLast(PDOutlineItem().apply { title = "Chapter 3"; setDestination(pdf.getPage(2)) })
            }
            pdf.save(File(folder, "source.pdf"))
        }
        runBlocking(Dispatchers.IO) { app.library.dao().importPdf(doc, rows) }
        model = ViewModelProvider(store, ViewModelProvider.AndroidViewModelFactory(app))[NotebookModel::class.java]
        model.open(doc)
        await { !model.busy && model.sessionAt(2) != null }
    }

    @After fun close() {
        store.clear()
        app.library.close()
    }

    private fun write(): DocumentPaneSession {
        val pane = requireNotNull(model.active)
        val ink = InkGesture(pane, Tool.INK, Vec2(50f, 60f), 1f, 1f)
        ink.append(StrokePoint(50f, 60f, .5f, 0f, 0f, 50))
        ink.append(StrokePoint(70f, 90f, .7f, 0f, 0f, 60))
        assertTrue(ink.finish())
        model.refresh()
        return pane
    }

    @Test fun rejectedSaveKeepsVisiblePageAndInkUntilExplicitRetry() {
        val obstacle = File(folder, "pages/p0.bin.tmp")
        assertTrue(obstacle.mkdirs())
        val pane = write()
        val target = requireNotNull(model.pages.plan().logicalIndex(6))
        model.jump(target)
        await { model.notice != null }
        assertEquals("save failed, stay on the page with unsaved ink", 0, model.index)
        assertSame(pane, model.active)
        assertEquals(1, pane.scene.elements.size)
        assertTrue(obstacle.delete())
        model.jump(target)
        await { model.active?.pageId == "p6" }
        assertEquals(6, model.index)
        assertEquals(pane.scene, runBlocking(Dispatchers.IO) { app.store.read(doc.id, "p0").scene })
    }

    @Test fun busyOutlineClickIsNotSilentlyDropped() {
        model.rename(doc.id, "renamed", false)
        assertTrue(model.busy)
        model.jump(5)
        assertTrue("busy click must explain why the page did not change", !model.notice.isNullOrBlank())
        await { !model.busy }
        model.jump(5)
        await { model.active?.pageId == "p5" }
        assertEquals(5, model.index)
    }

    @Test
    @Config(qualifiers = "w840dp-h1100dp")
    fun pageDialogStaysOnWriteFailureThenThumbnailBookmarkAndToolbarPublishTheRightPage() {
        model.insertPage(1, PageTemplate.DOTTED, 0)
        await { !model.busy && model.active != null && model.pdf?.outline != null }
        assertEquals(1, model.index)
        assertEquals(2, model.pdf!!.outline!!.single().sourcePdfPageIndex)
        val life = EditorLifecycle()
        ComposePanel { Editor(model, doc, life) {} }.use { editor ->
            editor.label("2 / 9")
            val draft = requireNotNull(model.active)
            val obstruction = File(folder, "pages/${draft.pageId}.bin.tmp")
            assertTrue(obstruction.mkdirs())
            write()
            editor.click("页面与目录")
            editor.click("1 · PDF 1")
            await { !model.busy && model.navigationError != null }
            editor.idle()
            editor.label(requireNotNull(model.navigationError))
            assertEquals(0, model.completedJumps)
            assertEquals(1, model.index)
            assertSame(draft, model.active)
            assertTrue(obstruction.delete())

            fun expect(source: Int, logical: Int) {
                await { !model.busy && model.active?.pageId == rows[source].id }
                editor.idle()
                editor.label("${logical + 1} / 9")
                assertEquals(logical, model.index)
                assertNotNull(model.active?.viewportSize)
            }
            // Retry on the original, still-open dialog. The inserted draft shifts source page 3.
            editor.click("1 · PDF 1")
            expect(0, 0)
            assertEquals(draft.scene, runBlocking(Dispatchers.IO) { app.store.read(doc.id, draft.pageId).scene })
            editor.click("页面与目录")
            editor.click("PDF 目录")
            editor.label("第 4 页")
            editor.click("Chapter 3")
            expect(2, 3)
            editor.click("下一页")
            expect(3, 4)
            assertEquals(3, model.completedJumps)
        }
    }

    @Test fun latestOutlineTargetWinsAgainstPendingScrollAndStaleFocusAfterReset() {
        val before = model.reset
        val first = write()
        model.focus(1, before)
        model.jump(rows[7])
        model.jump(rows[4])
        await { model.active?.pageId == "p4" && !model.busy }
        assertEquals(4, model.index)
        assertTrue(model.reset > before)
        model.focus(0, before)
        await { model.sessionAt(6) != null }
        assertEquals(4, model.index)
        assertEquals(first.scene, runBlocking(Dispatchers.IO) { app.store.read(doc.id, "p0").scene })
        model.jump(rows[0].copy(id = "gone"))
        await { !model.busy }
        assertEquals(4, model.index)
        assertTrue(model.navigationError?.contains("移除") == true)
    }

    @Test fun penThenPinchBeforePresentationStillPansWritesAndJumpsOnDialogReturn() {
        InkViewHarness(model).use { h ->
            val output = h.current
            output.present()
            h.advance()
            val before = requireNotNull(model.active).viewport.scale
            h.stroke(1000)
            assertEquals(1, model.active?.scene?.elements?.size)
            assertTrue(output.previews.isNotEmpty())
            val count = output.frames.size
            h.pinch(1500)
            h.advance()
            assertEquals("wait for the in-flight transaction", count, output.frames.size)
            output.present()
            h.advance()
            val zoom = output.frames.last().sheets.first { it.pane == model.active }.transform
            assertTrue("pinch must publish a zoomed viewport", zoom.scale > before * 2)
            h.event(1700, ACTION_DOWN, false, 120f to 140f)
            h.event(1720, ACTION_MOVE, false, 82f to 90f)
            h.event(1730, ACTION_UP, false, 82f to 90f)
            assertNotEquals(zoom, model.active?.viewport)
            h.stroke(2000)
            assertEquals(2, model.active?.scene?.elements?.size)
            h.view.onWindowFocusChanged(false)
            model.jump(rows[6])
            await { model.active?.pageId == "p6" }
            h.view.onWindowFocusChanged(true)
            output.present()
            h.advance()
            assertEquals(6, model.index)
            assertTrue(output.frames.last().sheets.any { it.pane?.pageId == "p6" })
            h.stroke(3000)
            assertEquals(1, model.active?.scene?.elements?.size)
            assertEquals(FlushResult.SAVED, model.flushBlocking())
        }
    }

    @Test fun submissionFaultAndMissingPresentationRebuildOnceAndIgnoreRetiredRenderer() {
        InkViewHarness(model).use { h ->
            val old = h.current
            old.fail = true
            old.present()
            h.view.onWindowFocusChanged(true)
            h.advance(80)
            assertTrue(old.released)
            val rebuilt = h.current
            assertNotSame(old, rebuilt)
            assertTrue(rebuilt.frames.isNotEmpty())
            old.present()
            h.advance(3100)
            assertEquals("missing confirmation must trigger recovery", 3, h.history.size)
            assertTrue(rebuilt.released)
            val last = h.current
            last.present()
            h.advance()
            assertFalse(last.released)
            assertTrue(last.frames.last().sheets.any { it.pane === model.active })
        }
    }

    @Test fun surfaceLossMidStrokeKeepsRealInkAndAStaleTransactionCannotAcknowledgeTheNewPage() {
        InkViewHarness(model).use { h ->
            val old = h.current
            h.event(1000, ACTION_DOWN, true, 160f to 200f)
            h.event(1010, ACTION_MOVE, true, 170f to 210f)
            h.recreateSurface()
            val ink = model.active!!.scene.elements.single() as StrokeElement
            assertEquals(listOf(1000L, 1010L), ink.points.map { it.timestampMs })
            assertTrue(old.released)
            val fresh = h.current
            old.present()
            h.view.onWindowFocusChanged(false)
            h.view.onWindowFocusChanged(true)
            h.advance()
            assertEquals(1, fresh.frames.size)
            fresh.present()
            h.advance()
            assertEquals(2, fresh.frames.size)
            h.event(2000, ACTION_DOWN, true, 160f to 200f)
            h.lifecycle.finishInput()
            model.jump(5)
            await { model.active?.pageId == "p5" }
            assertEquals(2, runBlocking(Dispatchers.IO) { app.store.read(doc.id, "p0").scene!!.elements.size })
        }
    }

    @Test fun fastScrollingConfirmsOnlyTheLatestFocusAndFailedSaveReturnsToLastConfirmedPage() {
        val epoch = model.reset
        repeat(600) { model.focus(1 + it % 6, epoch) }
        await { model.active?.pageId == "p6" }
        assertEquals(epoch, model.reset)
        val obstruction = File(folder, "pages/p6.bin.tmp")
        assertTrue(obstruction.mkdirs())
        val pane = write()
        model.focus(0, epoch)
        await { model.navigationError != null && model.reset != epoch }
        assertSame(pane, model.active)
        assertEquals(6, model.index)
        assertTrue(obstruction.delete())
        assertEquals(FlushResult.SAVED, model.flushBlocking())
    }

    @Test fun lateScenePresentationReplaysTheNewStrokeWithoutDoubleCommit() {
        InkViewHarness(model).use { h ->
            val output = h.current
            h.event(1000, ACTION_DOWN, true, 140f to 150f)
            h.event(1010, ACTION_MOVE, true, 152f to 159f)
            val before = output.previews.last()
            output.present()
            h.advance()
            val after = output.previews.last()
            assertTrue(after.gesture > before.gesture)
            assertSame(before.preview, after.preview)
            h.event(1020, ACTION_UP, true, 160f to 166f)
            assertTrue(output.commits.last())
            val stroke = model.active!!.scene.elements.single() as StrokeElement
            assertEquals(listOf(1000L, 1010L, 1020L), stroke.points.map { it.timestampMs })
            assertEquals(FlushResult.SAVED, model.flushBlocking())
        }
    }

    @Test fun repeatedTimeoutsStopRebuildingUntilManualRetryAndDetachReleasesTheReplacement() {
        val h = InkViewHarness(model)
        h.use {
            h.advance(16_000)
            assertEquals(3, h.history.size)
            assertTrue(h.history.all { it.released })
            val retry = h.view.children.filterIsInstance<Button>().single()
            assertTrue(retry.isShown)
            retry.performClick()
            h.advance()
            assertEquals(4, h.history.size)
            assertFalse(h.current.released)
            h.current.present()
            h.advance()
            assertFalse(retry.isShown)
        }
        assertTrue(h.current.released)
        h.current.present()
        h.advance(12_000)
        assertEquals(4, h.history.size)
    }
}
