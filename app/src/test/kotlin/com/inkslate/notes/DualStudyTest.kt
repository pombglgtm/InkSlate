package com.inkslate.notes

import android.net.Uri
import android.os.Looper
import android.view.MotionEvent.*
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.inkslate.canvas.*
import com.inkslate.pdf.*
import com.inkslate.storage.*
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33],application=InkApplication::class,shadows=[SoftwarePdf::class,SoftwarePage::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DualStudyTest {
    private val app get() = RuntimeEnvironment.getApplication() as InkApplication
    private val store = ViewModelStore()
    private val home by lazy { ViewModelProvider(store,ViewModelProvider.AndroidViewModelFactory(app))[NotebookModel::class.java] }
    private val space by lazy { Workspace(home) }
    private val dao get() = app.library.dao()
    private fun await(condition: () -> Boolean) {
        val limit = System.nanoTime()+TimeUnit.SECONDS.toNanos(15)
        while (!condition()) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.nanoTime()>limit) fail("timeout ${home.message} ${space.current?.message}")
            Thread.yield()
        }
    }
    private fun settled() = await { !home.busy && space.visible.all { !it.busy && it.active != null } }
    private fun note(): NotebookModel {
        space.resize(.5f)
        home.create("双开练习",PaperSize.A4,600f,800f,PageTemplate.BLANK)
        settled()
        return checkNotNull(space.current)
    }
    private fun duplicate(left: NotebookModel): NotebookModel {
        home.action { space.show(left.book!!,split=true) }
        settled()
        assertEquals("same-document split",2,space.visible.size)
        assertSame(left,space.visible.first())
        return space.visible.last()
    }

    private fun pdf(pages: Int = 14): NotebookModel {
        shadowOf(app.getSystemService(android.app.ActivityManager::class.java)!!).setMemoryClass(256)
        val source = File(app.cacheDir,"dual-study.pdf")
        PDDocument().use { pdf ->
            repeat(pages) { pdf.addPage(PDPage(PDRectangle(600f,800f))) }
            pdf.save(source)
        }
        space.resize(.5f)
        home.importPdf(Uri.fromFile(source))
        settled()
        assertEquals(home.message,pages,space.current?.pages?.size)
        return checkNotNull(space.current)
    }
    private fun InkViewHarness.keys() = current.painter.frame.sheets.flatMap { it.keys }

    @Test fun memoryPressureInOnePaneReplansAnUntouchedPeerAndItsDock() {
        val a = pdf()
        val b = duplicate(a)
        val tiles = a.pdf!!.tiles
        assertSame(b.pdf,a.pdf)
        val backend = tiles.software()
        b.jump(13)
        settled()
        b.toggleZoom()
        InkViewHarness(a,lifecycle=a.life).use { left ->
            InkViewHarness(b,lifecycle=b.life).use { right ->
                InkViewHarness(b,dock=true,lifecycle=b.life).use { dock ->
                    val views = listOf(left,right,dock)
                    fun loaded() = views.all { view ->
                        view.keys().any { !it.preview } && view.keys().all { tiles.peek(it) != null }
                    }
                    await { loaded() }
                    val old = right.keys().first { !it.preview }.generation
                    val once = AtomicBoolean()
                    backend.beforeRender = { page,_,_ ->
                        if (page == 6 && once.compareAndSet(false,true)) throw OutOfMemoryError("one allocation")
                    }
                    a.jump(6)
                    settled()
                    left.view.update(a.revision,a.dark)
                    await { a.message?.contains("已降低") == true }
                    assertTrue(once.get())
                    assertTrue(tiles.isCurrent(old+1))
                    for ((index,view) in views.withIndex()) {
                        val high = view.keys().filterNot { it.preview }
                        assertTrue("camera $index has wrong page: $high",high.any { it.page == if (index==0) 6 else 13 })
                        assertEquals("camera $index still holds retired tiles",setOf(old+1),high.map { it.generation }.toSet())
                    }
                    await { loaded() }
                    assertEquals(13,b.index)
                    assertTrue(b.rich!!.zoom.enabled)
                }
            }
        }
    }

    @Test fun aLateActionOnAnEvictedPageCannotOverwriteItsReplacement() {
        val a = pdf()
        val first = a.active!!
        val id = first.pageId
        a.jump(10)
        settled()
        a.jump(0)
        settled()
        val replacement = a.active!!
        assertNotSame(first.history,replacement.history)
        replacement.add(ShapeElement("current",Bounds(10f,10f,40f,70f),-1,1))
        first.add(TextElement("stale",Bounds(10f,10f,140f,70f),-1,2,"已过期"))
        space.stop(5000)
        assertEquals(replacement.scene,runBlocking { app.store.read(first.documentId,id).scene })
    }

    @Test fun clearingBothPanesCannotOverwriteTheFocusedReadingPageWithTheLastRetiredTab() {
        val left = pdf(18)
        val doc = left.book!!
        left.jump(5)
        settled()
        val right = duplicate(left)
        right.jump(16)
        settled()
        space.focus(left)
        space.stop(5_000)
        assertEquals(5,home.settings.lastPage(doc.id,left.pages))
        space.close()
        assertTrue(space.tabs.isEmpty())
        home.open(doc)
        settled()
        assertEquals("reading cursor follows focus, not disposal order",5,space.current!!.index)
    }

    @Test fun independentPagesAndZoomSurviveEitherCameraClosingAndOnlyTheLastOwnerRetiresThePdf() {
        val a = pdf(180)
        val book = a.book!!
        val shared = a.document!!
        val pdf = a.pdf!!
        val backend = pdf.tiles.software()
        a.jump(9)
        settled()
        val b = duplicate(a)
        assertSame(shared,b.document)
        assertSame(shared.writer,b.document!!.writer)
        assertSame(pdf,b.pdf)
        assertEquals(9,b.index)
        b.jump(179)
        settled()
        assertEquals(9,a.index)
        assertNotSame(a.active!!.history,b.active!!.history)
        InkViewHarness(a,lifecycle=a.life).use { left ->
            InkViewHarness(b,lifecycle=b.life).use { right ->
                val original = b.active!!.viewport
                left.pinch(1_000)
                assertTrue(a.active!!.viewport.scale>original.scale)
                assertEquals(original,b.active!!.viewport)
                val l = left.keys()
                val r = right.keys()
                assertTrue(l.any { it.page==9 && !it.preview })
                assertTrue(r.any { it.page==179 && !it.preview })
                await { (l+r).all { pdf.tiles.peek(it)!=null } }
                left.stroke(1_800)
                right.stroke(2_300)
                assertEquals(1,a.active!!.scene.elements.size)
                assertEquals(1,b.active!!.scene.elements.size)
                val firstPage = a.active!!.scene
                val lastPage = b.active!!.scene
                assertSame(b,space.current)
                space.closeTab(a.paneId)
                settled()
                assertSame(b,space.current)
                assertNull(a.document)
                assertSame(pdf,b.pdf)
                assertFalse(backend.closed)
                assertEquals(listOf(b),shared.panes)
                assertFalse(shared.paired)
                assertEquals(179,b.index)
                assertEquals(original,b.active!!.viewport)
                assertTrue(l.all { pdf.tiles.peek(it)==null })
                val stillWanted = right.keys()
                await { stillWanted.any { !it.preview } && stillWanted.all { pdf.tiles.peek(it)!=null } }
                assertEquals(firstPage,runBlocking { app.store.read(book.id,firstPage.pageId).scene })
                assertEquals(lastPage,runBlocking { app.store.read(book.id,lastPage.pageId).scene })
            }
        }
        val c = duplicate(b)
        assertSame(pdf,c.pdf)
        space.closeTab(c.paneId)
        settled()
        assertSame(b,space.current)
        assertSame(pdf,b.pdf)
        assertFalse(backend.closed)
        b.edit { add(TapeElement("after",Bounds(2f,30f,192f,60f),-1,10)) }
        space.closeTab(b.paneId)
        settled()
        await { backend.closed }
        assertTrue(shared.panes.isEmpty())
        assertNull(space.current)
        home.open(book)
        settled()
        val reopened = checkNotNull(space.current)
        assertEquals(179,reopened.index)
        assertNotNull(reopened.active!!.element("after"))
        assertNotSame(pdf,reopened.pdf)
    }

    @Test fun realInkEraseRevealAndUndoRefreshTheOtherFrameAndClearItsStaleVeil() {
        val a = note()
        val b = duplicate(a)
        val p = a.active!!
        val q = b.active!!
        InkViewHarness(a,lifecycle=a.life).use { left ->
            InkViewHarness(b,lifecycle=b.life).use { right ->
                val old = right.current.painter.frame
                val veil = right.view.veil
                veil.cover(old,160,216,1,1)
                assertNotNull(veil.snapshot)
                left.stroke(1000)
                val ink = p.scene.elements.single() as StrokeElement
                assertTrue(left.current.previews.isNotEmpty())
                assertSame(ink,q.element(ink.id))
                assertNull(veil.snapshot)
                val fresh = right.current.painter.frame
                assertTrue(fresh.revision>old.revision)
                assertSame(q,fresh.sheets.single().pane)
                b.setTools(q.tools.copy(tool=Tool.ERASER,eraser=EraseMode.STROKE))
                right.event(1500,ACTION_DOWN,true,140f to 160f)
                right.event(1520,ACTION_UP,true,160f to 180f)
                assertTrue(p.scene.elements.isEmpty())
                assertSame(p.scene,q.scene)
                a.edit { undo() }
                assertSame(ink,q.element(ink.id))
                b.edit { redo() }
                assertTrue(p.scene.elements.isEmpty())
                a.setTools(p.tools.copy(tool=Tool.TAPE))
                left.event(2000,ACTION_DOWN,true,90f to 300f)
                left.event(2020,ACTION_MOVE,true,415f to 300f)
                left.event(2050,ACTION_UP,true,440f to 300f)
                val tape = q.scene.tapes.single()
                assertFalse(tape.revealed)
                b.setTools(q.tools.copy(tool=Tool.INK))
                right.event(2500,ACTION_DOWN,true,220f to 300f)
                right.event(2520,ACTION_UP,true,220f to 300f)
                assertTrue(p.scene.tapes.single().revealed)
                assertEquals(1,q.scene.elements.size)
                p.selectOnly(tape.id)
                b.edit { toggleAllTapes() }
                assertTrue(p.selected.isEmpty())
                assertEquals(tape,p.scene.tapes.single())
                assertSame(p.scene,q.scene)
                space.stop(5000)
                assertEquals(q.scene,runBlocking { app.store.read(q.documentId,q.pageId).scene })
            }
        }
    }

    @Test fun heldShapeThenPeerScribbleUpdatesBothFramesAndTheLiveAnnotationFilter() {
        val a = note()
        val b = duplicate(a)
        val host = a.document!!
        val notes = host.annotations
        notes.start()
        await { notes.ready }
        InkViewHarness(a,lifecycle=a.life).use { left ->
            InkViewHarness(b,lifecycle=b.life).use { right ->
                val initial = right.current.painter.frame.revision
                left.event(1000,ACTION_DOWN,true,120f to 220f)
                left.event(1020,ACTION_MOVE,true,340f to 222f)
                left.advance(415)
                assertTrue(left.view.overlay.preview is Preview.Object)
                left.event(1450,ACTION_UP,true,340f to 222f)
                val shape = a.active!!.scene.elements.single() as ShapeElement
                assertSame(shape,b.active!!.element(shape.id))
                assertTrue(right.current.painter.frame.revision > initial)
                assertEquals(listOf(0),host.filtered(PageFilter.ANNOTATED))
                val first = left.current.painter.frame.revision
                right.event(1800,ACTION_DOWN,true,230f to 155f)
                for (n in 1..4) right.event(1800L+45*n,ACTION_MOVE,true,230f to if (n%2==1) 310f else 155f)
                right.event(2000,ACTION_UP,true,230f to 155f)
                assertTrue(a.active!!.scene.elements.isEmpty())
                assertSame(a.active!!.scene,b.active!!.scene)
                assertTrue(left.current.painter.frame.revision > first)
                assertTrue(host.filtered(PageFilter.ANNOTATED).isEmpty())
                a.edit { undo() }
                assertEquals(listOf(shape),b.active!!.scene.elements)
                assertEquals(listOf(0),host.filtered(PageFilter.ANNOTATED))
                b.edit { redo() }
                assertTrue(host.filtered(PageFilter.ANNOTATED).isEmpty())
                space.stop(5000)
                assertEquals(a.active!!.scene,runBlocking { app.store.read(host.book.id,a.active!!.pageId) }.scene)
            }
        }
    }

    @Test fun pendingStylusSamplesAreFlushedBeforeChangingThePairAndFailureRetainsBothCameras() {
        val a = note()
        val b = duplicate(a)
        val pane = b.active!!
        val id = pane.pageId
        val obstruction = File(app.filesDir,"documents/${pane.documentId}/pages/$id.bin.tmp")
        assertTrue(obstruction.mkdirs())
        InkViewHarness(b,lifecycle=b.life).use { right ->
            right.event(1000,ACTION_DOWN,true,100f to 250f)
            right.event(1050,ACTION_MOVE,true,450f to 255f)
            assertTrue(pane.scene.elements.isEmpty())
            a.addPage()
            settled()
            assertFalse(b.life.writing)
            assertEquals(1,pane.scene.elements.size)
            assertEquals(1,a.pages.size)
            assertTrue(a.message.orEmpty().contains("保存"))
            space.closeTab(b.paneId)
            settled()
            assertEquals(listOf(a,b),space.visible)
            assertTrue(home.message.orEmpty().contains("保存"))
            assertTrue(obstruction.delete()) // only this test's empty obstacle
            space.stop(5000)
            val saved = runBlocking { app.store.read(pane.documentId,id) }
            assertEquals(LoadStatus.OK,saved.status)
            assertEquals(pane.scene,saved.scene)
            space.toggle()
            settled()
            assertEquals(listOf(b),space.visible)
            assertSame(pane,b.active)
            right.stroke(1300)
            space.stop(5000)
            assertEquals(2,runBlocking { app.store.read(pane.documentId,id).scene!!.elements.size })
        }
    }

    @Test fun bookmarkIsPageLocalAndPersistsAcrossIndexShiftsPaperEditsRemovalAndReopen() {
        val a = note()
        repeat(5) { a.addPage(); settled() }
        val b = duplicate(a)
        a.jump(1)
        settled()
        val selected = a.active!!.pageId
        val peer = b.active!!.pageId
        val book = a.book!!
        a.toggleBookmark()
        settled()
        assertSame(a.pages,b.pages)
        assertFalse(b.pages[b.index].bookmarked)
        assertEquals(listOf(1),b.document!!.filtered(PageFilter.BOOKMARKED))
        b.jump(1)
        settled()
        assertTrue(b.pages[b.index].bookmarked)
        b.toggleBookmark()
        settled()
        assertFalse(a.pages[a.index].bookmarked)
        b.toggleBookmark()
        settled()
        b.jump(5)
        settled()
        b.toggleBookmark()
        settled()
        fun checkPages() {
            assertSame(a.pages,b.pages)
            assertEquals(a.pages,runBlocking { dao.pages(book.id) })
            for (pane in listOf(a,b)) assertEquals(pane.pages[pane.index].id,pane.active!!.pageId)
        }
        a.template(PageTemplate.GRID,PaperScope.ALL)
        settled()
        checkPages()
        assertTrue(a.pages.all { it.template == "GRID" })
        a.insertPage(0,PageTemplate.DOTTED,0)
        settled()
        checkPages()
        assertEquals(selected,a.active!!.pageId)
        assertEquals(peer,b.active!!.pageId)
        assertEquals(listOf(2,6),a.document!!.filtered(PageFilter.BOOKMARKED))
        a.movePage(2,6)
        settled()
        checkPages()
        assertEquals(selected,a.active!!.pageId)
        assertEquals(peer,b.active!!.pageId)
        assertEquals(listOf(5,6),b.document!!.filtered(PageFilter.BOOKMARKED))
        a.deletePage(5)
        settled()
        checkPages()
        assertEquals(selected,a.active!!.pageId)
        assertEquals(a.active!!.pageId,b.active!!.pageId)
        assertEquals(listOf(5),a.document!!.filtered(PageFilter.BOOKMARKED))
        assertFalse(a.pages.any { it.id==peer })
        b.deletePage()
        settled()
        checkPages()
        assertEquals(4,a.index)
        assertEquals(4,b.index)
        assertTrue(b.document!!.filtered(PageFilter.BOOKMARKED).isEmpty())
        b.toggleBookmark()
        settled()
        val finalId = b.active!!.pageId
        space.shelf()
        settled()
        space.close()
        home.open(book)
        settled()
        val restored = space.current!!
        assertEquals(listOf(finalId),restored.pages.filter { it.bookmarked }.map { it.id })
        assertEquals(finalId,restored.active!!.pageId)
    }

    @Test fun excerptFromTheComparisonPageKeepsItsLogicalOriginAndFindsTheCardInEitherDirection() {
        val a = pdf()
        val b = duplicate(a)
        val doc = a.book!!
        b.jump(8)
        settled()
        val source = b.pages[8]
        val region = Bounds(.11f,.27f,.62f,.39f)
        space.captured(b,source,region)
        val capture = checkNotNull(space.capture)
        assertEquals(8,capture.page.sourcePdfPageIndex)
        space.capture=null
        space.createNote(capture)
        settled()
        assertNull(a.document)
        assertSame(b,space.current)
        val note = space.visible.last()
        val card = note.active!!.scene.cards.single()
        assertEquals(doc.id,card.sourceDocId)
        assertEquals(8,card.sourcePageIndex)
        assertEquals(region,card.normalizedRect)
        val link = runBlocking { dao.link(card.excerptId) }!!
        b.insertPage(0,PageTemplate.GRID,0)
        settled()
        b.jump(0)
        settled()
        space.focus(note)
        space.follow(note,card)
        settled()
        assertSame(b,space.current)
        assertEquals(9,b.index)
        assertEquals(source.id to region,b.rich!!.highlight)
        home.action { space.openCard(link,note.book!!) }
        settled()
        assertSame(note,space.current)
        assertEquals(card,note.rich!!.focusCard)
        assertSame(card,note.active!!.selectedBox())
    }

    @Test fun fullRestoreRetiresBothCamerasAndRescansBookmarksAndAnnotationsForTheSameId() {
        val a = note()
        a.addPage()
        settled()
        val b = duplicate(a)
        val doc = a.book!!
        val opened = a.document!!
        a.toggleBookmark()
        settled()
        val mask = TapeElement("tape",Bounds(8f,17f,90f,54f),-1,0)
        b.edit { add(mask) }
        a.jump(0)
        settled()
        opened.annotations.start()
        await { opened.annotations.ready }
        val archive = File(app.cacheDir,"camera-full.zip")
        space.stop(5000)
        runBlocking { LibraryBackup(app.filesDir,app.library,app.store,::extractArchivePdf).export(archive) }
        b.edit { undo() }
        b.toggleBookmark()
        settled()
        assertTrue(opened.filtered(PageFilter.ANNOTATED).isEmpty())
        assertTrue(opened.filtered(PageFilter.BOOKMARKED).isEmpty())
        a.edit { add(TextElement("old",Bounds(15f,22f,170f,120f),-1,0,"旧内容")) }
        assertEquals(listOf(0),opened.filtered(PageFilter.ANNOTATED))
        val generation = app.store.generation
        space.restore(Uri.fromFile(archive))
        await { space.confirmRestore != null }
        assertEquals(listOf(a,b),space.visible)
        space.confirmRestore!!.complete(true)
        settled()
        assertEquals("恢复完成，搜索索引已重建",home.message)
        assertTrue(space.tabs.isEmpty())
        assertNull(a.document)
        assertNull(b.document)
        assertTrue(app.store.generation>generation)
        home.open(doc)
        settled()
        val restored = space.current!!.document!!
        assertNotSame(opened,restored)
        restored.annotations.start()
        await { restored.annotations.ready }
        assertEquals(listOf(1),restored.filtered(PageFilter.BOOKMARKED))
        assertEquals(listOf(1),restored.filtered(PageFilter.ANNOTATED))
        assertEquals(listOf(mask),runBlocking { app.store.read(doc.id,restored.pages[1].id) }.scene!!.elements)
        val blank = restored.pages.first()
        assertEquals(PageScene(blank.id,blank.width,blank.height),runBlocking { app.store.read(doc.id,blank.id) }.scene)
    }

    @Test fun draftsAndSelectionsAreLocalAndCannotOverwriteAnEditMadeByTheOtherBinding() {
        val a = note()
        val b = duplicate(a)
        val first = TextElement("initial",Bounds(30f,50f,220f,135f),-1,0,"第一版")
        a.edit { add(first) }
        b.beginText(b.active!!,first.frame.center,first)
        assertNull(a.rich!!.draft)
        assertSame(first,b.rich!!.draft!!.original)
        a.addPage()
        assertEquals(1,a.pages.size)
        assertEquals("请先完成当前编辑",a.message)
        val edited = first.copy(markdownText="另一个窗格")
        a.edit { updateElement(edited) }
        b.saveText(first.copy(markdownText="旧草稿"))
        assertSame(edited,b.active!!.element(first.id))
        assertEquals("文本框已更改，请重新打开",b.message)
        assertNotNull(b.rich!!.draft)
        b.rich!!.draft=null
        a.beginText(a.active!!,first.frame.center,edited)
        a.saveText(edited.copy(markdownText="第三版"))
        assertEquals("第三版",(b.active!!.element(first.id) as TextElement).markdownText)
        assertEquals(setOf(first.id),a.active!!.selected)
        assertTrue(b.active!!.selected.isEmpty())
    }

    private fun selectionExport(source: File,out: File) {
        check(out.isDirectory || out.mkdirs())
        val before = source.readBytes()
        space.resize(.5f)
        home.importPdf(Uri.fromFile(source))
        settled()
        val a = checkNotNull(space.current) { home.notice.orEmpty() }
        val host = a.document!!
        val original = a.pdf!!
        assertEquals(180,a.pages.size)
        assertArrayEquals(before,original.source.readBytes())
        a.jump(9)
        settled()
        val b = duplicate(a)
        b.jump(179)
        settled()
        assertEquals(9,a.index)
        assertEquals(179,b.index)
        assertSame(original,b.pdf)
        a.toggleBookmark()
        settled()
        b.toggleBookmark()
        settled()
        val pen = StrokeElement("ink",BrushType.BALLPOINT,0xff164896.toInt(),4f,1f,listOf(
            StrokePoint(50f,70f,.6f,0f,0f,10),StrokePoint(300f,100f,.7f,0f,0f,20)),0)
        a.edit { add(pen) }
        b.jump(11)
        settled()
        val tape = TapeElement("study",Bounds(124f,138f,313f,166f),0xff79d8bd.toInt(),1,revealed=true)
        b.edit { add(tape) }
        b.jump(179)
        settled()
        space.focus(a)
        host.annotations.start()
        await { host.annotations.ready }
        assertEquals(listOf(9,179),host.filtered(PageFilter.BOOKMARKED))
        assertEquals(listOf(9,11),host.filtered(PageFilter.ANNOTATED))
        assertEquals(9,a.index)
        assertEquals(179,b.index)
        println("DUAL left=${a.index+1} right=${b.index+1} sharedPdf=${a.pdf === b.pdf} owners=${host.panes.size}")

        fun deliver(name: String,subset: PageSubset,pages: List<Int>,keep: Boolean) {
            val request = ExportRequest(Output.VECTOR,host.book.id,a.active!!.pageId,keep,subset)
            assertEquals(pages,request.rows(host).map { it.pageIndex+1 })
            val sink = java.io.ByteArrayOutputStream()
            val uri = Uri.parse("content://test.inkslate/documents/$name")
            shadowOf(app.contentResolver).registerOutputStream(uri,sink)
            a.export(request,uri)
            assertTrue("shared export lock",b.busy)
            await { !a.busy && !b.busy }
            assertEquals("已导出 · ${Output.VECTOR.label}",a.notice)
            val result = out.resolve("$name.pdf")
            result.writeBytes(sink.toByteArray())
            PDDocument.load(source).use { input -> PDDocument.load(result).use { output ->
                assertEquals(pages.size,output.numberOfPages)
                pages.forEachIndexed { i,logical ->
                    val prior = input.getPage(logical-1)
                    val next = output.getPage(i)
                    assertEquals(prior.rotation,next.rotation)
                    val raw = prior.contentStreams.asSequence().map { stream ->
                        stream.cosObject.createRawInputStream().use { it.readBytes() }
                    }.toList()
                    val streams = next.contentStreams.asSequence().map { stream ->
                        stream.cosObject.createRawInputStream().use { it.readBytes() }
                    }.toList()
                    assertTrue(raw.isNotEmpty())
                    assertTrue(raw.all { old -> streams.any { it.contentEquals(old) } })
                    assertEquals(logical==10 || logical==12 && keep,streams.size>raw.size)
                    println("DELIVERY $name output=${i+1} source=$logical rotation=${next.rotation} encoded=${raw.size} kept=all total=${streams.size}")
                }
            } }
            assertTrue(app.cacheDir.listFiles().orEmpty().none { it.name.startsWith("export-") })
        }
        deliver("union",PageSubset.of(host),listOf(10,12,180),true)
        deliver("custom",PageSubset.of(host,PageRange.parse("180, 10-12，10",180)),listOf(10,11,12,180),false)
        assertArrayEquals(before,source.readBytes())
        assertArrayEquals(before,original.source.readBytes())
        space.stop(5000)
        assertEquals(tape,runBlocking { app.store.read(host.book.id,b.pages[11].id) }.scene!!.tapes.single())
    }

    @Test fun realImportDualReferenceAndDocumentDeliveryKeepOnlyTheRequestedLogicalPages() {
        val out = File("../build/reports/v1.1.0/samples/selection").apply { mkdirs() }
        val sample = out.resolve("source.pdf")
        PDDocument().use { pdf ->
            repeat(180) { i ->
                val sheet = PDPage(PDRectangle(600f,800f)).apply { rotation = i%4*90 }
                pdf.addPage(sheet)
                com.tom_roush.pdfbox.pdmodel.PDPageContentStream(pdf,sheet).use {
                    it.addRect(50f,50f,110f+i,12f)
                    it.fill()
                }
            }
            pdf.save(sample)
        }
        selectionExport(sample,out)
    }

    @After fun close() {
        store.clear()
        app.library.close()
    }

    @Test fun explicitSplitSharesPageHistoryAndSceneButNeverViewportOrSelection() {
        val a = note()
        val b = duplicate(a)
        assertNotSame(a.life,b.life)
        assertNotSame(a.rich,b.rich)
        assertNotSame(a.rich!!.zoom,b.rich!!.zoom)
        assertSame(a.rich!!.assets,b.rich!!.assets)
        assertSame(a.rich!!.images,b.rich!!.images)
        val left = a.active!!
        val right = b.active!!
        assertSame(left.history,right.history)
        assertSame(left.scene,right.scene)
        left.viewport = left.viewport.pan(Vec2(31f,17f))
        assertNotEquals(left.viewport,right.viewport)
        val card = TextElement("t",Bounds(1f,2f,101f,52f),1,0,"共享")
        val revision = b.revision
        left.add(card)
        assertTrue(b.revision>revision)
        assertSame(card,right.element("t"))
        right.selectOnly("t")
        assertTrue(left.selected.isEmpty())
        left.undo()
        assertTrue(right.selected.isEmpty())
        assertNull(right.selectionFrame())
        assertTrue(right.visible(card.bounds).isEmpty())
        right.redo()
        assertSame(card,left.visible(card.bounds).single())
        space.stop(5000)
        assertEquals(left.scene,runBlocking { app.store.read(left.documentId,left.pageId).scene })
    }
}
