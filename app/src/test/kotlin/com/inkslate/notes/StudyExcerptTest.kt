package com.inkslate.notes

import android.content.Context
import android.view.KeyEvent
import android.view.MotionEvent.*
import com.inkslate.canvas.*
import com.inkslate.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.GraphicsMode

internal class StudyExcerptTest : StudyFixture() {
    private val big = Bounds(.12f,.12f,.88f,.68f)
    private val small = Bounds(.28f,.3f,.64f,.44f)
    private val borders = MarginRatios(.3f,.5f,.5f,.3f,PageTemplate.DOTTED)

    @Test fun liveEditorPersistsUnicodeAcrossSavesLogicalIndexJumpsAndBothSearchPaths() {
        val pdf = openPdf()
        pdf.jump(1)
        settled()
        val link = capture(pdf,small)
        val note = space.visible.last()
        pdf.margins(pdf.pages[1],true,borders)
        settled()
        pdf.insertPage(0,PageTemplate.RULED,0)
        settled()
        pdf.jump(0)
        settled()
        pdf.editNote(link)
        val draft = pdf.rich!!.noteDraft!!
        val text = "第2题 %_ " + "𠀋".repeat(493)
        assertEquals(500,text.codePointCount(0,text.length))
        for (key in listOf(KeyEvent.KEYCODE_Z,KeyEvent.KEYCODE_Y,KeyEvent.KEYCODE_P,KeyEvent.KEYCODE_1))
            assertFalse(pdf.shortcut(KeyEvent(0,10,KeyEvent.ACTION_DOWN,key,0,KeyEvent.META_CTRL_ON),false))
        repeat(40) { draft.change("中间值 $it") }
        draft.change(text+"不应写入")
        assertEquals(text,draft.text)
        space.stop(5000)
        assertEquals(text,runBlocking { dao.link(link.excerptId) }?.note)
        await { pdf.document!!.excerpts[1]?.single()?.link?.note==text }
        pdf.finishNote(draft)
        settled()
        assertNull(pdf.rich!!.noteDraft)
        note.active!!.add(TextElement("text",Bounds(24f,88f,115f,152f),-1,5,"对照卡片"))
        space.stop(5000)
        val expected = link.copy(note=text)
        assertEquals(expected,runBlocking { dao.link(link.excerptId) })
        val local = runBlocking { pdf.search("%_") }.single { it.excerptId!=null }
        assertEquals(pdf.pages[2].id,local.pageId)
        val global = runBlocking { space.search("%_") }.single { it.excerptId!=null }
        assertEquals(2,global.pageIndex)
        assertEquals("摘录备注",global.kind)
        assertEquals(text,global.snippet)
        assertTrue(runBlocking { space.search("%X") }.none { it.excerptId!=null })
        pdf.jump(local)
        settled()
        assertEquals(2,pdf.index)
        assertEquals(pdf.pages[2].id to small,pdf.rich!!.highlight)
        pdf.jump(0)
        settled()
        home.action { space.show(pdf.book!!,hit=global) }
        settled()
        assertEquals(2,pdf.index)
        assertEquals(pdf.pages[2].id to small,pdf.rich!!.highlight)
        space.openCard(link) // A note update cannot invalidate the stable card address.
        settled()
        assertEquals(link.targetDocId,space.current!!.book!!.id)
        val card = note.active!!.scene.cards.single()
        assertEquals(card,note.rich!!.focusCard)
        space.follow(note,card)
        settled()
        assertSame(pdf,space.current)
        assertEquals(pdf.pages[2].id to small,pdf.rich!!.highlight)
        space.closeTab(note.paneId)
        settled()
        runBlocking {
            dao.softDelete(link.targetDocId,false)
            assertTrue(dao.global("%_").none { it.excerptId!=null })
            assertTrue(pdf.search("%_").none { it.excerptId!=null })
            dao.restoreItem(link.targetDocId,false)
            assertEquals(expected,dao.link(link.excerptId))
        }
    }

    @Test fun boundedDraftRetriesWriteFailureAndCannotCommitAnOlderValueLast() = runBlocking {
        val link = ExcerptLinkEntity("id","t","p","d",1,0f,.1f,.4f,.8f,10)
        val accepting = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val attempts = mutableListOf<String>()
        val draft = ExcerptNoteDraft(link,this) { value ->
            attempts+=value
            if (attempts.size==1) { started.complete(Unit); accepting.await() }
            if (attempts.size==2) throw java.io.IOException("synthetic")
        }
        draft.change("一")
        started.await()
        repeat(220) { draft.change("二 $it") }
        accepting.complete(Unit)
        assertFalse(draft.flush().await())
        assertTrue(draft.failed)
        assertEquals(listOf("一","二 219"),attempts)
        assertTrue(draft.flush().await())
        assertFalse(draft.failed)
        assertEquals(listOf("一","二 219","二 219"),attempts)
    }

    private fun remove(open: Boolean,delete: Boolean,trash: Boolean=false) {
        val pdf = openPdf()
        val link = capture(pdf,small)
        val note = space.visible.last()
        val old = note.active!!
        val original = old.scene.cards.single()
        val moved = original.copy(rotation=.31f,zIndex=11)
        old.updateElement(moved)
        note.margins(note.pages.first(),false,borders)
        settled()
        val card = note.active!!.scene.cards.single()
        val stale = note.active!!
        assertEquals(moved.frame.move(Vec2(note.pages[0].marginLeft,note.pages[0].marginTop)),card.frame)
        val target = note.book!!
        runBlocking { dao.updateNote(link,"答题要点") }
        await { pdf.document!!.excerpts[0]?.single()?.link?.note=="答题要点" }
        val originalPng = ImageAssets(app.filesDir,target.id).read(card.assetName,384)
        val png = runBlocking { ExcerptImages(app).load(link) }
        assertTrue(originalPng.width<=384 && originalPng.height<=384)
        assertNotNull(png)
        assertTrue(originalPng.sameAs(png))
        if (!open) {
            space.closeTab(note.paneId)
            settled()
            assertNull(space.opened(target.id))
        } else {
            stale.selectOnly(card.id)
            assertTrue(link.targetPageId in note.document!!.annotations)
        }
        if (trash) runBlocking { dao.softDelete(target.id,false) }
        space.unlink(link,delete)
        settled()
        await { pdf.document!!.excerptCount==0 }
        assertNull(runBlocking { dao.link(link.excerptId) })
        if (trash) runBlocking { dao.restoreItem(target.id,false) }
        val after = runBlocking { app.store.read(target.id,link.targetPageId).scene }!!
        if (delete) assertTrue(after.elements.isEmpty()) else assertEquals(card.asImage(),after.elements.single())
        if (open) {
            assertTrue(note.active!!.selected.isEmpty())
            assertEquals(!delete,link.targetPageId in note.document!!.annotations)
            assertEquals(after,note.active!!.scene)
            note.edit { undo() }
            assertEquals(after,note.active!!.scene)
            stale.add(TextElement("late",Bounds(10f,10f,80f,60f),-1,23,"old"))
        } else {
            home.action { space.show(target,true) }
            settled()
            assertEquals(after,space.opened(target.id)?.active?.scene)
        }
        space.stop(5000)
        runBlocking {
            assertEquals(after,app.store.read(target.id,link.targetPageId).scene)
            app.store.reconcileNotes(target.id,listOf(link.targetPageId))
            assertNull(dao.link(link.excerptId))
        }
        assertNull(runBlocking { ExcerptImages(app).load(link) })
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) fun unlinkOpenTargetPreservesImageGeometryAndPreventsUndoResurrection() = remove(true,false)
    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) fun unlinkClosedTargetPreservesImageGeometryOnReopen() = remove(false,false)
    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) fun deleteOpenTargetResetsAnnotationAndSelection() = remove(true,true)
    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) fun deleteClosedTargetRemovesOnlyTheCardOnDisk() = remove(false,true)
    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) fun deleteTrashedTargetCannotBeRevivedByTrashRestore() = remove(false,true,true)

    @Test fun delayedEmptyExcerptQueryCannotRetireTheSnapshotDuringResize() {
        val pdf = openPdf()
        InkViewHarness(pdf,lifecycle=pdf.life).use { h ->
            h.current.present()
            h.advance()
            h.resize(710,960,0)
            val bitmap = checkNotNull(h.view.veil.snapshot)
            val rev = pdf.revision
            // Room's initial empty result can arrive between cover and the replacement surface.
            pdf.document!!.publishExcerpts(emptyList())
            assertSame(bitmap,h.view.veil.snapshot)
            assertEquals(rev,pdf.revision)
        }
    }

    @Test fun noteOnlyAndHiddenLinkChangesDoNotDiscardCoveredPixels() {
        val pdf = openPdf()
        val link = capture(pdf,small)
        val doc = pdf.document!!
        InkViewHarness(pdf,lifecycle=pdf.life).use { h ->
            h.current.present()
            h.advance()
            h.resize(712,903,0)
            val before = checkNotNull(h.view.veil.snapshot)
            val rev = pdf.revision
            runBlocking { dao.updateNote(link,"不改框体") }
            await { doc.excerpts[0]?.single()?.link?.note=="不改框体" }
            assertSame(before,h.view.veil.snapshot)
            assertEquals(rev,pdf.revision)
            // Hit testing may still refer to the original frame. Editing must see the new draft.
            pdf.editNote(link)
            assertEquals("不改框体",pdf.rich!!.noteDraft?.text)
            pdf.finishNote(pdf.rich!!.noteDraft!!)
            settled()
            runBlocking { dao.deleteLink(link.excerptId) }
            await { doc.excerptCount==0 }
            assertNull(h.view.veil.snapshot)
            h.current.present()
            h.advance(140)
            pdf.settings.changeExcerptFrames(false)
            h.view.update(pdf.revision,false)
            h.current.present()
            h.advance()
            h.resize(711,904,0)
            val hidden = checkNotNull(h.view.veil.snapshot)
            runBlocking { dao.insertLink(link) }
            await { doc.excerptCount==1 }
            assertSame(hidden,h.view.veil.snapshot)
            assertFalse(h.current.painter.frame.showExcerpts)
            pdf.settings.changeExcerptFrames(true)
            h.view.update(pdf.revision,false)
            assertNull(h.view.veil.snapshot)
            assertEquals(link,h.current.painter.frame.sheets.first().excerpts.single().link)
        }
    }

    @Test fun overlappingFramesPreferSmallestAndNeverStealPenEraseBrakeOrDoubleZoom() {
        val pdf = openPdf()
        capture(pdf,big)
        val note = space.visible.last()
        val inner = capture(pdf,small,note)
        pdf.margins(pdf.pages[0],false,borders)
        settled()
        assertTrue(pdf.settings.showExcerptFrames)
        val frames = object : MotionFrames {
            override val now get() = android.os.SystemClock.uptimeMillis()
            val queue = mutableListOf<Runnable>()
            override fun post(frame: Runnable) { queue+=frame }
            override fun remove(frame: Runnable) { queue.remove(frame) }
        }
        InkViewHarness(pdf,lifecycle=pdf.life,frames=frames).use { h ->
            h.current.present()
            h.advance()
            val pane = pdf.active!!
            val sheet = h.current.painter.frame.sheets.first()
            val box = pdf.pages[0].pdfRect.excerptArea(small)
            assertEquals(inner,sheet.excerptAt(box.center))
            assertNull(sheet.excerptAt(Vec2(10f,40f)))
            val point = sheet.transform.screen(box.center)
            val pair = point.x to point.y
            val state = pdf.rich!!
            fun tap(t: Long,pen: Boolean=false) {
                h.event(t,ACTION_DOWN,pen,pair)
                h.event(t+18,ACTION_UP,pen,pair)
            }
            tap(1000)
            assertEquals(inner,state.excerptBar?.link)
            assertEquals(sheet.transform.screen(box.center).x,state.excerptBar!!.screenBounds.center.x,.01f)
            tap(1110)
            assertNull(state.excerptBar)
            assertEquals(1,frames.queue.size)
            h.event(1800,ACTION_DOWN,false,320f to 700f)
            repeat(7) { h.event(1810+it*10L,ACTION_MOVE,false,320f to (665f-it*35)) }
            h.event(1880,ACTION_UP,false,320f to 420f)
            assertEquals(1,frames.queue.size)
            tap(1910)
            assertTrue(frames.queue.isEmpty())
            assertNull(state.excerptBar)
            pdf.jump(0)
            settled()
            h.view.update(pdf.revision,false)
            h.current.present()
            h.advance()
            tap(2500)
            assertEquals(inner,state.excerptBar?.link)
            note.settings.changeExcerptFrames(false)
            h.advance()
            h.view.update(pdf.revision,false)
            assertFalse(pdf.settings.showExcerptFrames)
            assertNull(state.excerptBar)
            assertTrue(h.current.painter.frame.sheets.first().excerpts.isEmpty())
            InkSettings(app.getSharedPreferences("pens",Context.MODE_PRIVATE)).use { assertFalse(it.showExcerptFrames) }
            tap(3300)
            assertNull(state.excerptBar)
            pdf.settings.changeExcerptFrames(true)
            h.advance()
            h.view.update(pdf.revision,false)
            pdf.setTools(pane.tools.copy(tool=Tool.ERASER))
            tap(4100)
            assertNull(state.excerptBar)
            pdf.setTools(pane.tools.copy(tool=Tool.INK))
            h.event(5000,ACTION_DOWN,true,pair)
            h.event(5010,ACTION_MOVE,true,point.x+86 to point.y)
            h.event(5020,ACTION_UP,true,point.x+132 to point.y)
            assertNull(state.excerptBar)
            assertTrue(pane.scene.elements.single() is StrokeElement)
        }
    }
}
