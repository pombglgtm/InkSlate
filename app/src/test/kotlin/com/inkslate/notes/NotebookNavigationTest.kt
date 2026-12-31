package com.inkslate.notes

import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent.*
import android.widget.Button
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.platform.ViewRootForTest
import androidx.core.view.descendants
import androidx.core.view.children
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.room.withTransaction
import com.inkslate.canvas.*
import com.inkslate.pdf.PdfNight
import com.inkslate.pdf.PdfQuality
import com.inkslate.pdf.PdfTiles
import com.inkslate.pdf.PdfTileKey
import com.inkslate.storage.*
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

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

    @Test fun reopeningPdfUsesPageIdentityAfterInsertionThenClampsAnAbsentLastPage() {
        fun exit() { model.leave(); await { !model.busy && model.book==null } }
        fun resume() { model.open(doc); await { !model.busy && model.active!=null } }
        model.jump(7)
        await { !model.busy && model.active?.pageId=="p7" }
        exit()
        val blank = rows[0].copy(id="interleaf",sourcePdfPageIndex=null)
        val shifted = listOf(blank)+rows.map { it.copy(pageIndex=it.pageIndex+1) }
        runBlocking { model.catalog.applyPlan(doc.id,rows,shifted) }
        resume()
        assertEquals("p7",model.active!!.pageId)
        assertEquals(8,model.index)
        exit()
        runBlocking { model.catalog.applyPlan(doc.id,shifted,shifted.dropLast(2)) }
        resume()
        assertEquals(6,model.index)
        assertEquals("p5",model.active!!.pageId)
        model.insertPage(1,PageTemplate.DOTTED,0)
        await { !model.busy && model.active!=null }
        assertEquals("p5",model.active!!.pageId)
        assertEquals(7,model.index)
        model.deletePage(1)
        await { !model.busy && model.active!=null }
        assertEquals("p5",model.active!!.pageId)
        assertEquals(6,model.index)
        exit()
        resume()
        assertEquals("p5",model.active!!.pageId)
    }

    private fun reopenOnTablet(): PdfTiles {
        model.leave()
        await { !model.busy && model.book == null }
        shadowOf(app.getSystemService(android.app.ActivityManager::class.java)!!).setMemoryClass(512)
        model.open(doc)
        await { !model.busy && model.sessionAt(2) != null }
        return requireNotNull(model.pdf).tiles
    }

    // Real workers can post completed tiles after the current Looper turn.
    private fun InkViewHarness.awaitRender(condition: () -> Boolean) {
        var ticks = 0
        var next = System.nanoTime()
        await {
            if (ticks < 20 && System.nanoTime() >= next) {
                advance(50)
                next = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100)
                ticks++
            }
            condition()
        }
    }

    @Test
    @Config(shadows = [SoftwarePdf::class, SoftwarePage::class])
    fun changingQualityReplacesTheVisibleFrameWithoutLosingPreviewOrMovingInk() {
        val pdf = reopenOnTablet()
        val backend = pdf.software()
        val pane = write()
        InkViewHarness(model).use { h ->
            val painter = h.current.painter
            val origin = pane.viewport
            fun main() = painter.frame.sheets.first { it.pane === pane }
            val base = main().keys.single { it.preview }
            await { pdf.peek(base) != null }
            val preview = requireNotNull(pdf.peek(base))
            val revisions = model.revision
            for (level in listOf(PdfQuality.ULTRA, PdfQuality.STANDARD, PdfQuality.HIGH, PdfQuality.ULTRA)) {
                val old = main().keys.filterNot { it.preview }
                assertTrue(old.isNotEmpty())
                h.awaitRender { old.all { pdf.peek(it) != null } }
                val retained = requireNotNull(pdf.peek(old.first()))
                val count = h.current.frames.size
                h.current.present()
                // New tiles stream immediately. Hold the next allocation at
                // the native boundary while checking retirement of the old level.
                val resume = CountDownLatch(1)
                backend.beforeRender = { _,_,_ -> check(resume.await(5,TimeUnit.SECONDS)) }
                try {
                    model.settings.changeQuality(level)
                    h.view.update(model.revision, model.dark)
                    assertEquals(0, pdf.cached("detail"))
                    assertTrue(old.none { pdf.peek(it) != null })
                    assertFalse(retained.isRecycled)
                    assertSame(preview, pdf.peek(base))
                } finally {
                    resume.countDown()
                    backend.beforeRender = null
                }
                val next = main().keys.filterNot { it.preview }
                assertTrue(next.isNotEmpty() && next.all { it.generation > old.first().generation })
                main().checkSampleDensity(level)
                h.advance()
                assertTrue(h.current.frames.size > count)
                assertSame(painter.frame, h.current.frames.last())
                assertEquals(origin, pane.viewport)
                assertEquals(revisions, model.revision)
                assertEquals(1, pane.scene.elements.size)
            }
            h.awaitRender { main().keys.all { pdf.peek(it) != null } }
        }
    }

    @Test
    @Config(shadows = [SoftwarePdf::class, SoftwarePage::class])
    fun repeatedAllocationFailureStopsAfterPreviewRetryAndTheNextQualityChangeRecovers() {
        val pdf = reopenOnTablet()
        val page = pdf.software()
        val calls = AtomicInteger()
        InkViewHarness(model).use { h ->
            fun visible() = h.current.painter.frame.sheets.flatMap { it.keys }
            h.awaitRender { visible().isNotEmpty() && visible().all { pdf.peek(it) != null } }
            page.beforeRender = { _, _, _ ->
                calls.incrementAndGet()
                throw OutOfMemoryError("synthetic allocation failure")
            }
            model.settings.changeQuality(PdfQuality.ULTRA)
            h.view.update(model.revision, model.dark)
            h.awaitRender { calls.get() >= 2 && visible().isNotEmpty() && visible().all { it.preview } }
            assertTrue(visible().all { maxOf(it.width, it.height) <= 512 })
            h.awaitRender { model.message?.contains("渲染失败") == true }
            h.advance(600)
            assertEquals(3, calls.get())
            assertEquals(0, pdf.cached("detail"))
            page.beforeRender = null
            model.settings.changeQuality(PdfQuality.STANDARD)
            h.view.update(model.revision, model.dark)
            h.awaitRender { visible().all { pdf.peek(it) != null } }
            val restored = h.current.painter.frame.sheets.first { sheet -> sheet.keys.any { !it.preview } }
            restored.checkSampleDensity(PdfQuality.STANDARD)
            assertFalse(h.current.released)
        }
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
    fun busyPageActionsDisableTogetherAndRestoreOnlyAvailableCommands() {
        model.insertPage(1, PageTemplate.DOTTED, 0)
        await { !model.busy && model.active != null }
        fun ComposePanel.expect(add: Boolean, remove: Boolean, paper: Boolean) {
            idle()
            click("更多")
            val direction = if (model.continuous) "切换横向翻页" else "切换纵向连续滚动"
            for ((name, enabled) in listOf("加页" to add, "删页" to remove, "纸张模板" to paper,
                direction to add, "导出" to add))
                assertEquals(name, enabled, SemanticsProperties.Disabled !in label(name))
            click("关闭菜单")
        }
        val life = EditorLifecycle()
        ComposePanel { Editor(model, doc, life) {} }.use { editor ->
            editor.expect(true, true, true)
            // Keep a real write queued while the editor recomposes, independent of host speed.
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            runBlocking {
                val lock = launch(Dispatchers.IO) {
                    app.library.withTransaction {
                        entered.complete(Unit)
                        release.await()
                    }
                }
                try {
                    withTimeout(5000) { entered.await() }
                    model.rename(doc.id, "renamed", false)
                    editor.expect(false, false, false)
                    assertTrue(model.busy)
                } finally {
                    release.complete(Unit)
                    lock.join()
                }
            }
            await { !model.busy }
            editor.expect(true, true, true)
            editor.click("下一页")
            await { !model.busy && model.index == 2 }
            editor.expect(true, true, false)
        }
        model.leave()
        await { !model.busy && model.book == null }
        model.create("Single", PaperSize.A4, 600f, 800f, PageTemplate.BLANK)
        await { !model.busy && model.active != null }
        ComposePanel { Editor(model, model.book!!, life) {} }.use {
            it.expect(true, false, true)
        }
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

    @Test fun resizeZeroAtAttachAndInvalidHolderWaitForANonzeroValidSurface() {
        InkViewHarness(model, start = false).use { h ->
            assertTrue("no renderer before measurement", h.history.isEmpty())
            h.advance()
            assertTrue(h.history.isEmpty())
            h.resize(800, 1080,waitMs=0)
            assertEquals(1, h.history.size)
            assertEquals(800 to 1080, h.current.width to h.current.height)
            assertEquals(1,h.current.tickets.size)
            assertTrue(h.view.veil.isShown)
            assertNull(h.view.veil.snapshot)
            for ((w, height, valid) in listOf(Triple(0, 0, true), Triple(800, 0, true),
                Triple(0, 1080, true), Triple(800, 1080, false))) {
                val old = h.current
                val count = h.history.size
                h.surfaceChanged(w, height, valid)
                assertTrue(old.released)
                assertFalse(h.view.veil.isShown)
                h.advance(3100)
                assertEquals(count, h.history.size)
                h.surfaceChanged(800, 1080)
                assertEquals(count + 1, h.history.size)
                assertEquals(1, h.current.tickets.size)
                assertFalse(h.current.released)
                assertTrue(h.view.veil.isShown)
                h.current.present()
                h.advance(0)
                assertFalse(h.view.veil.isShown)
            }
        }
    }

    @Test fun resizeSameSizeNotificationLeavesAnActiveStrokeAlone() {
        InkViewHarness(model).use { h ->
            val old = h.current
            h.event(1000, ACTION_DOWN, true, 160f to 200f)
            h.surfaceChanged(800, 1080)
            assertSame(old, h.current)
            assertFalse(old.released)
            assertTrue("still writing", model.active!!.scene.elements.isEmpty())
            h.event(1020, ACTION_UP, true, 170f to 210f)
            val stroke = model.active!!.scene.elements.single() as StrokeElement
            assertEquals(listOf(1000L, 1020L), stroke.points.map { it.timestampMs })
        }
    }

    @Test fun pdfAndPaperZoomChipUsesFitDeadZoneHidesInImmersiveAndAnimatesReset() {
        for (ratio in listOf(.98f,1f,1.02f)) assertNull(zoomLabel(ratio*2,2f))
        assertEquals(97,zoomLabel(1.94f,2f))
        assertEquals(165,zoomLabel(3.3f,2f))
        fun verify() {
            InkViewHarness(model,lifecycle=model.life).use { h ->
                val pane = checkNotNull(model.active)
                val fit = pane.viewport
                assertNull(model.zoomPercent)
                h.pinch(1000)
                val enlarged = pane.viewport.scale
                assertTrue(enlarged > fit.scale)
                val percent = checkNotNull(model.zoomPercent)
                val caption = "$percent% · 复位"
                ComposePanel { ZoomReset(model,model.life) }.use { ui ->
                    ui.label(caption)
                    model.immersive = true
                    ui.idle()
                    assertTrue(runCatching { ui.label(caption) }.isFailure)
                    model.immersive = false
                    ui.idle()
                    assertTrue(ui.label(caption)[SemanticsActions.OnClick].action!!.invoke())
                    // idleFor() can drain every nested Choreographer frame. Stop at the first movement.
                    val clock = shadowOf(Looper.getMainLooper())
                    var steps = 0
                    while (pane.viewport.scale == enlarged && steps++ < 100) clock.runOneTask()
                    assertTrue("fit=$fit enlarged=$enlarged mid=${pane.viewport} size=${pane.viewportSize}",
                        pane.viewport.scale > fit.scale && pane.viewport.scale < enlarged)
                    h.advance(240)
                    ui.idle()
                    assertEquals(fit,pane.viewport)
                    assertNull(model.zoomPercent)
                    assertTrue(runCatching { ui.label(caption) }.isFailure)
                }
            }
        }
        verify()
        model.leave()
        await { !model.busy && model.book == null }
        model.create("Sheet",PaperSize.A4,600f,800f,PageTemplate.BLANK)
        await { !model.busy && model.active != null }
        verify()
    }

    @Test fun resizeReleaseFenceHandlesLateDuplicateAndLostCallbacks() {
        InkViewHarness(model).use { h ->
            val old = h.current.apply { deferredRelease = true }
            h.resize(700,980)
            h.resize(680,950)
            assertSame(old,h.current)
            val release = old.completion!!
            release()
            release()
            h.advance()
            assertEquals(2,h.history.size)
            assertEquals(680,h.current.width)
            val stuck = h.current.apply { deferredRelease = true }
            h.resize(650,900)
            release()
            h.advance(3100)
            assertSame(stuck,h.current)
            val retry = h.view.children.filterIsInstance<Button>().single()
            assertTrue(retry.isShown)
            assertFalse(h.view.veil.isShown)
            assertNull(h.view.veil.snapshot)
            retry.performClick()
            h.advance()
            val live = h.current
            live.present()
            stuck.completion!!()
            release()
            h.advance(3100)
            assertEquals(3,h.history.size)
            assertSame(live,h.current)
            assertFalse(live.released)
            assertFalse(retry.isShown)
        }
    }

    @Test fun resizePendingWorkDiesWithSurfaceBackgroundZeroOrDetach() {
        val h = InkViewHarness(model)
        h.use {
            h.resize(751,951,8)
            h.resize(750,950,8)
            h.destroySurface()
            h.advance(200)
            assertFalse(h.view.veil.isShown)
            assertEquals(2,h.history.size)
            h.surfaceChanged(750,950,waitMs=0)
            assertEquals(3,h.history.size)
            h.surfaceChanged(740,940,waitMs=8)
            h.surfaceChanged(732,932,waitMs=8)
            h.surfaceChanged(0,0)
            assertFalse(h.view.veil.isShown)
            assertEquals(4,h.history.size)
            h.resize(720,920)
            assertEquals(5,h.history.size)
            h.resize(711,911,8)
            h.resize(710,910,8)
            h.background()
            h.advance(500)
            assertFalse(h.view.veil.isShown)
            assertEquals(6,h.history.size)
            h.foreground()
            h.advance(160)
            assertEquals(7,h.history.size)
            assertFalse(h.current.released)
            h.resize(601,801,8)
            h.resize(600,800,8)
        }
        h.advance(3500)
        assertEquals(8,h.history.size)
        assertNull(h.view.veil.snapshot)
        assertTrue(h.history.all { it.released })
    }

    @Test fun resizeParentLayoutRetiresIdleBuffersBeforeFinishingTheStroke() {
        InkViewHarness(model).use { h ->
            val old = h.current
            old.present()
            h.advance()
            h.event(1000, ACTION_DOWN, true, 160f to 200f)
            h.event(1010, ACTION_MOVE, true, 170f to 210f)
            h.resize(720, 980)
            assertFalse("no commit to the outgoing Surface", old.commits.contains(true))
            assertTrue(old.released)
            assertEquals(1, old.inkAtRelease)
            assertTrue(old.coveredAtRelease)
            assertEquals(2, h.history.size)
            assertEquals(720 to 980, h.current.width to h.current.height)
            assertEquals(listOf(false), h.current.commits)
            val pane = model.active!!
            assertEquals(Vec2(720f, 980f), pane.viewportSize)
            assertEquals(pane.viewport, h.current.frames.single().sheets.first { it.pane === pane }.transform)
            assertEquals(1, pane.scene.elements.size)
        }
    }

    @Test fun resizeDragAcrossOldCommitDeadlinesNeverSpendsTheRecoveryBudget() {
        InkViewHarness(model).use { h ->
            h.current.present()
            h.advance()
            h.stroke(1000)
            assertTrue(h.current.commits.last())
            h.event(1100, ACTION_DOWN, true, 152f to 180f)
            // The first transaction is an ink commit. Never deliver any retired completion.
            repeat(8) { i ->
                val old = h.current
                old.record()
                h.advance(1600)
                assertFalse("another generation's timeout fired", old.released)
                h.resize(790 - 10 * i, 1070 - 10 * i)
                assertTrue(old.released)
                assertEquals(i + 2, h.history.size)
                assertEquals(listOf(false), h.current.commits)
            }
            h.current.present()
            h.advance(3100)
            assertEquals(9, h.history.size)
            assertFalse(h.current.released)
            assertFalse(h.view.children.filterIsInstance<Button>().single().isShown)
            val scene = model.active!!.scene
            assertEquals(listOf(listOf(1000L, 1010L, 1020L), listOf(1100L)),
                scene.elements.map { (it as StrokeElement).points.map { p -> p.timestampMs } })
            assertEquals(FlushResult.SAVED, model.flushBlocking())
            assertEquals(scene, runBlocking(Dispatchers.IO) { app.store.read(doc.id, "p0").scene })
        }
    }

    @Test
    @Config(shadows = [TestInkTransaction::class])
    fun resizeWithoutDestroyDiscardsUnconfirmedDrawsAndAcknowledgesFirstZoomAndInk() {
        InkViewHarness(model).use { h ->
            val pane = model.active!!
            h.event(1000, ACTION_DOWN, true, 160f to 200f)
            h.event(1010, ACTION_MOVE, true, 170f to 210f)
            assertTrue(h.current.previews.isNotEmpty())
            // Only the holder changes. Leave the scene drawn, with no completion or destruction.
            for ((w, height) in listOf(780 to 1080, 780 to 980, 760 to 940, 800 to 1080)) {
                val old = h.current
                old.record()
                h.surfaceChanged(w, height)
                assertTrue("retire a drawn but unconfirmed renderer on resize", old.released)
                assertNotSame(old.painter, h.current.painter)
                assertEquals(w to height, h.current.width to h.current.height)
                assertEquals(listOf(false), h.current.commits)
                assertEquals(1, pane.scene.elements.size)
            }
            assertEquals(5, h.history.size)
            assertEquals(1, h.history.first().inkAtRelease)
            assertFalse(h.history.first().commits.contains(true))
            h.event(1020, ACTION_UP, true, 180f to 212f)
            val stroke = pane.scene.elements.single() as StrokeElement
            assertEquals(listOf(1000L, 1010L), stroke.points.map { it.timestampMs })
            assertEquals(FlushResult.SAVED, model.flushBlocking())
            fun saved() = runBlocking(Dispatchers.IO) { app.store.read(doc.id, "p0").scene }
            assertEquals(pane.scene, saved())

            val fresh = h.current
            fresh.record()
            val scale = pane.viewport.scale
            h.pinch(1800)
            h.history.dropLast(1).reversed().forEach { it.presentRecorded() }
            h.advance()
            assertEquals("old confirmations cannot release the new flight", 1, fresh.frames.size)
            fresh.presentRecorded()
            h.advance()
            assertEquals(2, fresh.frames.size)
            val zoom = fresh.frames.last().sheets.first { it.pane === pane }.transform
            assertTrue(zoom.scale > scale * 2)
            assertEquals(pane.viewport, zoom)
            fresh.record()
            fresh.presentRecorded()
            h.advance()
            h.stroke(2500)
            assertEquals(listOf(false, false, true), fresh.commits)
            fresh.record()
            fresh.presentRecorded()
            h.advance(3100)
            assertEquals("no stale timeout or rebuild", 5, h.history.size)
            assertFalse(fresh.released)
            assertFalse(h.view.children.filterIsInstance<Button>().single().isShown)
            assertEquals(2, pane.scene.elements.size)
            assertEquals(FlushResult.SAVED, model.flushBlocking())
            assertEquals(pane.scene, saved())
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

    private fun ComposePanel.inputNumber(value: String) = edit {
        find { SemanticsActions.SetText in it }[SemanticsActions.SetText].action!!(AnnotatedString(value))
    }

    @Test fun numberPickerRejectsBadPagesAndUsesTheRealSaveBarrierForButtonAndIme() {
        val obstacle = File(folder,"pages/p0.bin.tmp")
        assertTrue(obstacle.mkdirs())
        val original = model.active!!
        InkViewHarness(model,lifecycle=model.life).use { h ->
            h.current.present()
            h.advance()
            ComposePanel { PagePosition(model,model.life::finishInput) }.use { ui ->
                h.event(1000,ACTION_DOWN,true,126f to 154f)
                h.event(1020,ACTION_MOVE,true,160f to 187f)
                assertTrue(model.life.writing)
                ui.click("1 / 8")
                assertFalse(model.life.writing)
                assertEquals(1,original.scene.elements.size)
                assertTrue(model.rich!!.pagePicker)
                val oldTools=original.tools
                for (code in listOf(android.view.KeyEvent.KEYCODE_1,android.view.KeyEvent.KEYCODE_5,
                    android.view.KeyEvent.KEYCODE_DEL,android.view.KeyEvent.KEYCODE_ENTER,
                    android.view.KeyEvent.KEYCODE_DPAD_RIGHT,android.view.KeyEvent.KEYCODE_P)) {
                    assertFalse(model.shortcut(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN,code),false))
                }
                assertEquals(oldTools,original.tools)
                for ((text,error) in listOf("" to "请输入页码","42x" to "页码只能包含数字",
                    "-1" to "页码只能包含数字"," 2" to "页码只能包含数字","0" to "请输入 1 到 8 之间的页码",
                    "9" to "请输入 1 到 8 之间的页码","9".repeat(128) to "请输入 1 到 8 之间的页码")) {
                    if (text.isNotEmpty()) ui.inputNumber(text)
                    ui.click("跳转")
                    ui.label(error)
                    assertEquals(0,model.index)
                    assertFalse(model.busy)
                }
                ui.inputNumber("8")
                ui.click("跳转")
                await { !model.busy && model.navigationError!=null }
                assertSame(original,model.active)
                assertEquals(0,model.completedJumps)
                assertFalse(model.rich!!.pagePicker)
                assertTrue(obstacle.delete())
                ui.click("1 / 8")
                ui.inputNumber("8")
                ui.edit { ui.find { SemanticsActions.OnImeAction in it }[SemanticsActions.OnImeAction].action!!() }
                await { !model.busy && model.active?.pageId=="p7" }
                assertEquals(1,model.completedJumps)
                assertEquals(original.scene,runBlocking(Dispatchers.IO) { app.store.read(doc.id,"p0").scene })
                ui.idle()
                ui.click("8 / 8")
                ui.inputNumber("1")
                ui.click("跳转")
                await { !model.busy && model.active?.pageId=="p0" }
                assertEquals(2,model.completedJumps)
                assertFalse(model.rich!!.pagePicker)
                assertEquals(original.scene,model.active!!.scene)
            }
        }
    }

    @Test fun focusedPickerRoutesHardwareDigitsBackspaceAndEnterToItsField() {
        val tools=model.active!!.tools
        ComposePanel { PagePosition(model,model.life::finishInput) }.use { ui ->
            ui.click("1 / 8")
            val root=ShadowDialog.getLatestDialog()!!.window!!.decorView as android.view.ViewGroup
            val host=root.descendants.filterIsInstance<ViewRootForTest>().first()
            root.dispatchWindowFocusChanged(true)
            fun field()=ui.find { SemanticsActions.SetText in it }
            ui.edit { field()[SemanticsActions.OnClick].action!!() }
            assertEquals(true,field()[SemanticsProperties.Focused])
            fun type(code: Int) {
                for (action in listOf(KeyEvent.ACTION_DOWN,KeyEvent.ACTION_UP)) {
                    val key=KeyEvent(action,code)
                    assertFalse(model.shortcut(key,false))
                    host.view.dispatchKeyEvent(key)
                }
                ui.idle()
            }
            type(KeyEvent.KEYCODE_3)
            assertEquals("3",field()[SemanticsProperties.EditableText].text)
            type(KeyEvent.KEYCODE_DEL)
            assertEquals("",field()[SemanticsProperties.EditableText].text)
            type(KeyEvent.KEYCODE_ENTER)
            ui.label("请输入页码")
            assertEquals(0,model.completedJumps)
            type(KeyEvent.KEYCODE_5)
            type(KeyEvent.KEYCODE_ENTER)
            await { !model.busy && model.index==4 && model.active?.pageId=="p4" }
            assertEquals(1,model.completedJumps)
            assertEquals(tools,model.active?.tools)
            assertFalse(model.rich!!.pagePicker)
        }
    }

    @Test @Config(qualifiers="w480dp-h800dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun accessibilityCanSetPageAfterAnInterruptedPressThatNeverStartedDragging() {
        ComposePanel { PagePosition(model,model.life::finishInput) }.use { ui ->
            ui.click("1 / 8")
            val root = ShadowDialog.getLatestDialog()!!.window!!.decorView as android.view.ViewGroup
            val host = root.descendants.filterIsInstance<ViewRootForTest>().first()
            host.measureAndLayoutForTest()
            host.updateSemanticsForTest()
            fun nodes(n: SemanticsNode): List<SemanticsNode> = listOf(n)+n.children.flatMap(::nodes)
            val point = nodes(host.semanticsOwner.rootSemanticsNode).single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("快速定位页码")==true
            }.touchBoundsInRoot.center
            val now = android.os.SystemClock.uptimeMillis()
            for (action in listOf(ACTION_DOWN,ACTION_CANCEL)) {
                val event = android.view.MotionEvent.obtain(now,now,action,point.x,point.y,0)
                try { host.view.dispatchTouchEvent(event) } finally { event.recycle() }
                ui.idle()
            }
            assertEquals(0,model.completedJumps)
            assertTrue(model.rich!!.pagePicker)
            ui.edit { ui.label("快速定位页码")[SemanticsActions.SetProgress].action!!(6f) }
            assertFalse(model.rich!!.pagePicker)
            await { !model.busy && model.index==5 }
            assertEquals(1,model.completedJumps)
        }
    }

    @Test @Config(qualifiers="w480dp-h800dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun realSliderPreviewsWithoutJumpingAndCommitsOnceOnUpButNeverOnCancel() {
        ComposePanel { PagePosition(model,model.life::finishInput) }.use { ui ->
            ui.click("1 / 8")
            val dialog = ShadowDialog.getLatestDialog()!!
            val root = dialog.window!!.decorView as android.view.ViewGroup
            val host = root.descendants.filterIsInstance<ViewRootForTest>().first()
            host.measureAndLayoutForTest()
            host.updateSemanticsForTest()
            fun nodes(n: SemanticsNode): List<SemanticsNode> = listOf(n)+n.children.flatMap(::nodes)
            val slider = nodes(host.semanticsOwner.rootSemanticsNode).single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("快速定位页码")==true
            }
            val area = slider.touchBoundsInRoot
            assertTrue(area.width>120 && area.height>24)
            ui.inputNumber("3")
            var time=android.os.SystemClock.uptimeMillis()
            fun send(action: Int,fraction: Float) {
                val now=android.os.SystemClock.uptimeMillis()
                if (action==ACTION_DOWN) time=now
                val e=android.view.MotionEvent.obtain(time,now,action,area.left+area.width*fraction,area.center.y,0)
                try { host.view.dispatchTouchEvent(e) } finally { e.recycle() }
                ui.idle()
            }
            for (last in listOf(ACTION_CANCEL,ACTION_UP)) {
                send(ACTION_DOWN,.02f)
                for (n in 1..10) {
                    // Drag past the thumb's end stop, including Material's touch slop.
                    send(ACTION_MOVE,n*.11f)
                    assertTrue(model.rich!!.pagePicker)
                    assertEquals(0,model.index)
                    assertEquals(0,model.completedJumps)
                    assertFalse(model.busy)
                }
                ui.label("第 8 / 8 页")
                if (last==ACTION_UP) {
                    val pixels=android.graphics.Bitmap.createBitmap(host.view.width,host.view.height,
                        android.graphics.Bitmap.Config.ARGB_8888)
                    host.view.draw(android.graphics.Canvas(pixels))
                    val folder=File("../build/reports/polish-w2/samples/compose").apply { mkdirs() }
                    folder.resolve("page-jump.png").outputStream().use {
                        assertTrue(pixels.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it))
                    }
                }
                send(last,1.10f)
                if (last==ACTION_CANCEL) {
                    assertTrue(model.rich!!.pagePicker)
                    assertEquals(0,model.completedJumps)
                    assertEquals(0,model.index)
                    ui.label("第 3 / 8 页")
                    assertEquals("3",ui.find { SemanticsActions.SetText in it }[SemanticsProperties.EditableText].text)
                }
            }
            await { !model.busy && model.index==7 }
            assertEquals(1,model.completedJumps)
            assertFalse(model.rich!!.pagePicker)
        }
    }

    @Test @Config(shadows=[SoftwarePdf::class,SoftwarePage::class])
    fun nightChangesDiscardTheCoveredPdfBeforeOrAfterTheOldTransactionReachesTheView() {
        reopenOnTablet()
        model.dark=true
        InkViewHarness(model,lifecycle=model.life).use { h ->
            h.current.present()
            h.advance()
            for ((i,early) in listOf(true,false).withIndex()) {
                val mode=if (early) PdfNight.DIM else PdfNight.SMART
                // This case needs an allocated old frame. Collect unreferenced
                // fixtures only near the real guard, before the single resize.
                val available=snapshotTestHeadroom(h.view.width,h.view.height)
                h.resize(710+i,960,0)
                val output=h.current
                val old=output.tickets.last()
                val bitmap=checkNotNull(h.view.veil.snapshot) {
                    "Missing old frame: step=$i available=$available sheets=${output.painter.frame.sheets.size}"
                }
                assertNotEquals(mode,output.painter.frame.night)
                val rev=model.revision
                model.settings.changePdfNight(mode)
                assertEquals(rev,model.revision)
                if (early) {
                    output.painter.presented(old)
                    h.advance(0)
                    assertNull(h.view.veil.snapshot)
                }
                h.view.update(rev,true)
                assertNull(h.view.veil.snapshot)
                assertFalse(bitmap.isRecycled)
                output.painter.presented(old)
                h.advance()
                assertTrue(h.view.veil.isShown)
                assertTrue(output.tickets.last()>old)
                assertEquals(mode,output.frames.last().night)
                assertSame(model.pdf!!.tiles,output.frames.last().sheets.first().pdf)
                output.present()
                h.advance(140)
                assertFalse(h.view.veil.isShown)
                assertFalse(output.released)
            }
        }
    }

    @Test @Config(shadows=[SoftwarePdf::class,SoftwarePage::class])
    fun aQueuedPdfRepaintCannotResubmitTheOldNightFrameWhileComposeIsBehind() {
        val pdf = reopenOnTablet()
        model.dark = true
        InkViewHarness(model,lifecycle=model.life).use { h ->
            h.current.present()
            h.advance()
            h.resize(711,961,0)
            val output = h.current
            val old = output.tickets.last()
            val keys = output.painter.frame.sheets.flatMap { it.keys }
            assertTrue(keys.any { !it.preview })
            h.awaitRender { keys.all { pdf.peek(it) != null } }
            h.advance(20)
            assertEquals(old,output.tickets.last())
            assertNotNull(h.view.veil.snapshot)
            model.settings.changePdfNight(PdfNight.DIM)
            output.painter.presented(old)
            // A PDF invalidation is already queued. Let Choreographer run before Compose.
            h.advance(40)
            h.view.update(model.revision,true)
            h.advance(40)
            assertTrue(h.view.veil.isShown)
            assertNull(h.view.veil.snapshot)
            assertTrue(output.tickets.last() > old)
            assertEquals(PdfNight.DIM,output.frames.last().night)
            output.present()
            h.advance()
            assertFalse(h.view.veil.isShown)
        }
    }

    @Test @Config(shadows=[SoftwarePdf::class,SoftwarePage::class])
    fun attachedInkViewReadsLogicalNeighboursAfterDetailAndReusesThemOnReturn() {
        val pdf = reopenOnTablet()
        val backend = pdf.software()
        model.dark = true
        if (model.continuous) model.toggleLayout()
        await { !model.busy && !model.continuous }
        fun cached(i: Int) = pdf.drawable(PdfTileKey(i,1,1,0,0,true))?.second
        InkViewHarness(model,lifecycle=model.life).use { h ->
            h.awaitRender { cached(2)!=null }
            val seen = java.util.concurrent.CopyOnWriteArrayList<Int>()
            backend.beforeRender = { page,_,_ -> seen.add(page) }
            fun jump(index: Int) {
                model.jump(index)
                await { !model.busy && model.index==index }
                h.view.update(model.revision,model.dark)
                h.current.present()
                h.advance(20)
            }
            jump(5)
            h.awaitRender { (3..7).all { cached(it)!=null } }
            val page = h.current.painter.frame.sheets.single()
            assertTrue(page.keys.all { it.page==5 && pdf.peek(it)!=null })
            val current = checkNotNull(cached(5))
            val next = checkNotNull(cached(6))
            val order = seen.toList()
            println("INK_READ anchor=5 order=$order")
            assertEquals(page.keys.size,order.takeWhile { it==5 }.size)
            assertEquals(listOf(6,4,7,3),order.drop(page.keys.size))
            val cachedSizes = setOf(current.width to current.height,next.width to next.height)
            assertTrue(cachedSizes.all { (w,h) -> maxOf(w,h)>516 })
            val previewCalls = java.util.concurrent.CopyOnWriteArrayList<Int>()
            backend.beforeRender = { page,image,_ ->
                if (image.width to image.height in cachedSizes) previewCalls.add(page)
            }
            jump(6)
            assertSame(next,pdf.peek(h.current.painter.frame.sheets.single().keys.first()))
            jump(5)
            assertSame(current,pdf.peek(h.current.painter.frame.sheets.single().keys.first()))
            assertTrue("no preview redraw on either cached page: $previewCalls",previewCalls.none { it==5 || it==6 })
        }
    }

    @Test @Config(shadows=[SoftwarePdf::class,SoftwarePage::class])
    fun movingInkViewPublishesTheInFlightPreviewBeforeUpAndDefersEveryCrop() {
        val pdf = reopenOnTablet()
        val backend = pdf.software()
        model.dark = true
        assertTrue(model.continuous)
        InkViewHarness(model,lifecycle=model.life).use { h ->
            fun visible() = h.current.painter.frame.sheets.flatMap { it.keys }
            h.awaitRender { pdf.drawable(PdfTileKey(2,1,1,0,0,true))!=null }
            val started = CountDownLatch(1)
            val gate = CountDownLatch(1)
            val calls = java.util.concurrent.CopyOnWriteArrayList<Int>()
            backend.beforeRender = { page,_,_ ->
                calls += page
                if (page==5 && started.count!=0L) {
                    started.countDown()
                    check(gate.await(5,TimeUnit.SECONDS))
                }
            }
            try {
                model.jump(5)
                await { !model.busy && model.index==5 }
                h.view.update(model.revision,true)
                assertTrue(started.await(5,TimeUnit.SECONDS))
                val key = visible().single { it.preview && it.page==5 }
                val positions = mutableSetOf<Float>()
                h.event(2000,ACTION_DOWN,false,300f to 710f)
                repeat(30) { i ->
                    h.event(2008L+8*i,ACTION_MOVE,false,300f to (655f-i*3.375f))
                    h.current.present()
                    h.advance(8)
                    positions += h.current.painter.frame.sheets.first { it.keys.contains(key) }.transform.offset.y
                }
                assertEquals(30,positions.size)
                assertNull(pdf.peek(key))
                repeat(2) { h.current.present(); h.advance(17) }
                val before = h.current.frames.size
                gate.countDown()
                await { visible().filter { it.preview }.all { pdf.peek(it)!=null } }
                // No new MOVE, UP or model update: only a PDF cache notification can
                // request this repaint. Stay below 75 ms since the final input sample.
                var ticks=0
                var next=System.nanoTime()
                await {
                    if (ticks<25 && System.nanoTime()>=next) {
                        h.advance(1)
                        ticks++
                        next=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(8)
                    }
                    h.current.frames.size>before
                }
                val previews=visible().filter { it.preview }
                val crops=visible().filterNot { it.preview }
                assertEquals(listOf(5,6),previews.map { it.page })
                assertEquals(listOf(5,6),calls.take(2))
                assertTrue(crops.isNotEmpty())
                h.awaitRender { crops.all { pdf.peek(it)!=null } }
                assertTrue(calls.size>=2+crops.size)
                assertTrue(h.current.previews.isEmpty())
                println("INK_MOVE offsets=${positions.size} native=$calls newFrames=${h.current.frames.size-before} cropsWhileMoving=${crops.size}")
                h.event(2260,ACTION_UP,false,300f to (655f-29*3.375f))
                h.awaitRender { crops.all { pdf.peek(it)!=null } }
            } finally { gate.countDown() }
        }
    }

    @Test @Config(shadows=[SoftwarePdf::class,SoftwarePage::class])
    fun pdfFingerDoubleTapUsesRealAnimationPostsAndRestoresWithoutLosingStoredInk() {
        val pdf = reopenOnTablet()
        val original = write()
        InkViewHarness(model,lifecycle=model.life).use { h ->
            val initial = original.viewport
            val scene = original.scene
            val point = Vec2(346f,428f)
            fun double(t: Long) {
                for (at in listOf(t,t+151)) {
                    h.event(at,ACTION_DOWN,false,point.x to point.y)
                    h.event(at+21,ACTION_UP,false,point.x to point.y)
                }
                h.advance(350)
                h.current.present()
                h.advance(18)
            }
            double(1000)
            assertEquals(2.2f,original.viewport.scale/initial.scale,.001f)
            assertTrue((initial.world(point)-original.viewport.world(point)).length()<.01f)
            val frame = h.current.painter.frame
            val keys = frame.sheets.first().keys.filterNot { it.preview }
            assertTrue(keys.isNotEmpty())
            h.awaitRender { keys.all { pdf.peek(it)!=null } }
            double(1700)
            assertEquals(initial,original.viewport)
            assertSame(scene,original.scene)
            assertTrue(h.current.previews.isEmpty())
            assertEquals(0,model.completedJumps)
        }
    }

}
