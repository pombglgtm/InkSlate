package com.inkslate.storage

import androidx.room.Room
import com.inkslate.canvas.*
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class PageEditsTest {
    private val app = RuntimeEnvironment.getApplication()
    private val root = app.filesDir
    private val doc = DocumentEntity("d",null,"练习","A4",300f,400f,"BLANK")
    private val first = PageEntity("a",doc.id,0,300f,400f,"BLANK",bookmarked=true)
    private val last = PageEntity("z",doc.id,2,600f,400f,"RULED")
    private val shape = TextElement("text",Bounds(10f,30f,110f,60f),-1,1,"原页",.05f)
    private val original = PageScene(first.id,300f,400f,listOf(shape))
    private val ratios = MarginRatios(.5f,1f,.25f,.5f,PageTemplate.GRID)
    private val invalidations = mutableListOf<String?>()
    private fun page(id: String,suffix: String="") = File(root,"documents/d/pages/$id.bin$suffix")

    private fun test(block: suspend (Library,PageFiles,LibraryDao)->Unit) = runBlocking {
        val db = Room.databaseBuilder(app,Library::class.java,"edit.db").allowMainThreadQueries().build()
        try {
            val dao = db.dao()
            val files = PageFiles(AtomicPageFileStore(root),dao) { invalidations.add(it) }
            dao.create(doc,first)
            dao.insertPage(first.copy(id="blank",pageIndex=1))
            dao.insertPage(last)
            files.save(doc.id,original)
            files.save(doc.id,original.copy(pageId=last.id,width=last.width))
            invalidations.clear()
            block(db,files,dao)
        } finally { db.close() }
    }

    @Test fun sparseBatchChangesOnlyExistingFilesAndCannotBeOverwrittenByRetiredWriter() = test { db,files,dao ->
        val before = dao.document("d")!!
        val old = files.revision("d")
        page("a").copyTo(page("a",".recovery.bin"))
        val saved = PageEdits(db,files).margins(0,"d",dao.pages("d"),null,ratios)
        assertEquals(listOf(true,false,true),saved.rows.map { saved.annotations.getValue(it.id) })
        assertEquals(saved.rows,dao.pages("d"))
        assertTrue(saved.rows.first().bookmarked)
        assertEquals(150f,saved.rows.first().marginLeft,0f)
        assertEquals(300f,saved.rows.last().marginLeft,0f)
        assertEquals(750f,saved.rows.first().totalW,0f)
        assertEquals(listOf("d"),invalidations)
        assertTrue(dao.document("d")!!.updatedAt>before.updatedAt)
        assertEquals(LoadStatus.MISSING,files.read("d","blank").status)
        assertFalse(page("a",".recovery.bin").exists())
        assertArrayEquals(page("a").readBytes(),page("a",".bak").readBytes())
        assertEquals(160f,(files.read("d","a").scene!!.elements.single() as TextElement).x,0f)
        assertTrue(runCatching { files.save(0,"d",original,old) }.isFailure)
        assertEquals(750f,files.read("d","a").scene!!.width,0f)
        assertEquals("a",dao.search("d","原页").first().pageId)
        page("a").writeBytes(byteArrayOf(0))
        assertEquals(750f,files.read("d","a").scene!!.width,0f)
    }

    @Test fun lastPageOutsideStopsBeforeAnyWriteAndStalePlansAreRejected() = test { db,files,dao ->
        val initial = dao.pages("d")
        val rows = PageEdits(db,files).margins(0,"d",initial,null,ratios).rows
        val expanded = files.read("d","z").scene!!
        files.save("d",expanded.copy(elements=listOf(shape)))
        val bytes = page("a").readBytes()
        val stamp = dao.document("d")
        val events = mutableListOf<String>()
        invalidations.clear()
        val change = PageEdits(db,files) { events.add(it) }
        assertTrue(runCatching { change.margins(0,"d",initial,"a",ratios) }.isFailure)
        val refusal = runCatching { change.margins(0,"d",rows,null,MarginRatios()) }.exceptionOrNull()
        assertTrue(refusal?.message.orEmpty().contains("该留白区已有笔迹"))
        assertTrue(events.isEmpty())
        assertEquals(stamp,dao.document("d"))
        assertEquals(rows,dao.pages("d"))
        assertArrayEquals(bytes,page("a").readBytes())
        assertTrue(invalidations.isEmpty())
        assertFalse(needsPageRecovery(root))
    }

    @Test fun emptyRightMarginCanBeResetOnOnePageOrAtomicallyAcrossTheBook() = test { db,files,dao ->
        val edits = PageEdits(db,files)
        val right = MarginRatios(right=.5f)
        suspend fun apply(id: String?,value: MarginRatios) = edits.margins(0,"d",dao.pages("d"),id,value)
        fun mark(x: Float) = StrokeElement("m",BrushType.HIGHLIGHTER,0xffffcd33.toInt(),24f,.35f,
            listOf(StrokePoint(x,100f,.5f,0f,0f,0),StrokePoint(120f,100f,.5f,0f,0f,30)),0)
        val nearLeft = original.copy(elements=listOf(mark(2f)))
        assertTrue(nearLeft.elements.single().bounds.l < 0f)
        files.save("d",nearLeft)
        apply(null,right)
        val single = apply("a",MarginRatios())
        assertEquals(listOf(0f,150f,300f),single.rows.map { it.marginRight })
        assertEquals(nearLeft,files.read("d","a").scene)
        apply("a",right)

        // A right-edge highlight on the last page must reject the entire batch before any write.
        val rows = dao.pages("d")
        val z = files.read("d","z").scene!!
        files.save("d",z.copy(elements=listOf(mark(last.width-2f))))
        val before = listOf(page("a"),page("a",".bak"),page("z"),page("z",".bak")).associateWith { it.readBytes() }
        val stamp = dao.document("d")
        val revision = files.revision("d")
        invalidations.clear()
        val events = mutableListOf<String>()
        val batch = PageEdits(db,files) { events.add(it) }
        val error = runCatching { batch.margins(0,"d",rows,null,MarginRatios()) }.exceptionOrNull()
        assertEquals("该留白区已有笔迹或内容，请先移开或清除后再缩小留白",error?.message)
        assertTrue(events.isEmpty() && invalidations.isEmpty())
        assertEquals(stamp,dao.document("d"))
        assertEquals(revision,files.revision("d"))
        assertEquals(rows,dao.pages("d"))
        before.forEach { (file,bytes) -> assertArrayEquals(bytes,file.readBytes()) }

        files.save("d",z)
        val reset = apply(null,MarginRatios())
        assertTrue(reset.rows.all { it.marginRight==0f })
        assertEquals(reset.rows,dao.pages("d"))
        assertEquals(nearLeft,files.read("d","a").scene)
        assertEquals(z.copy(width=last.width),files.read("d","z").scene)
        assertEquals(LoadStatus.MISSING,files.read("d","blank").status)
    }

    @Test fun ioAndMetadataFailuresRestoreTheExactPairAndOldRescueFile() = test { db,files,dao ->
        files.save("d",original.copy(elements=emptyList()))
        page("a",".bak").copyTo(page("a",".recovery.bin"))
        val before = listOf(page("a"),page("a",".bak"),page("a",".recovery.bin"),page("z")).associateWith { it.readBytes() }
        val rows = dao.pages("d")
        val doc = dao.document("d")
        for (fail in listOf("prepared","retired","installed","metadata")) {
            var reached = false
            val editor = PageEdits(db,files) { if (it == fail) { reached=true; throw IOException(fail) } }
            assertTrue(runCatching { editor.margins(0,"d",rows,null,ratios) }.isFailure)
            assertTrue(fail,reached)
            assertEquals(rows,dao.pages("d"))
            assertEquals(doc,dao.document("d"))
            before.forEach { (key,value) -> assertArrayEquals(value,key.readBytes()) }
            assertFalse(page("z",".bak").exists())
            assertFalse(needsPageRecovery(root))
        }
    }

    @Test fun allocationFailureAfterInstallingAFileRollsBackAndSurfacesAsAnActionError() = test { db,files,dao ->
        val rows = dao.pages("d")
        val editor = PageEdits(db,files) { if (it=="installed") throw OutOfMemoryError("synthetic") }
        val error = runCatching { editor.margins(0,"d",rows,null,ratios) }.exceptionOrNull()
        val chain = generateSequence(error) { it.cause }.toList()
        assertTrue(chain.toString(),error is IllegalStateException && error.message?.contains("内存不足") == true &&
            chain.last() is OutOfMemoryError)
        assertEquals(rows,dao.pages("d"))
        assertEquals(original,files.read("d","a").scene)
        assertFalse(needsPageRecovery(root))
    }

    @Test fun cleanupDenialAfterTheRoomCommitCannotPreventPublication() = test { db,files,dao ->
        val editor = PageEdits(db,files) { if (it=="committed") throw SecurityException("cleanup denied") }
        val rows = dao.pages("d")
        val before = files.revision("d")
        val result = editor.margins(0,"d",rows,"a",ratios)
        assertEquals(result.rows,dao.pages("d"))
        assertEquals(before+1,files.revision("d"))
        assertTrue(needsPageRecovery(root))
        recoverLibrary(root,db)
        assertFalse(needsPageRecovery(root))
        assertEquals(750f,files.read("d","a").scene!!.width,0f)
    }

    @Test fun blockedStagingCleanupCannotHideAnAlreadyCommittedRevision() = test { db,files,dao ->
        val obstacle = File(root,"page-edit/held")
        val editor = PageEdits(db,files) { if (it=="committed") obstacle.writeText("test") }
        val old = files.revision("d")
        val result = editor.margins(0,"d",dao.pages("d"),"a",ratios)
        assertEquals(result.rows,dao.pages("d"))
        assertTrue(files.revision("d")>old)
        assertEquals("test",obstacle.readText())
        assertTrue(needsPageRecovery(root))
        assertTrue(runCatching { files.save(0,"d",original,old) }.isFailure)
        assertEquals(750f,files.read("d","a").scene!!.width,0f)
        assertTrue(obstacle.delete())
        PageEdits(db,files).margins(0,"d",result.rows,"a",MarginRatios())
        assertEquals(original,files.read("d","a").scene)
        assertFalse(needsPageRecovery(root))
    }

    @Test fun failedRollbackBlocksTheNextReaderUntilTheOriginalPairCanBeRestored() = test { db,files,dao ->
        val rows = dao.pages("d")
        val before = page("a").readBytes()
        val sentinel = File(page("a"),"held")
        val editor = PageEdits(db,files) { if (it=="installed") {
            check(page("a").renameTo(File(root,"staged-test.bin")))
            check(page("a").mkdir())
            sentinel.writeText("blocked")
            throw IOException("denied")
        } }
        assertTrue(runCatching { editor.margins(0,"d",rows,"a",ratios) }.isFailure)
        assertEquals(rows,dao.pages("d"))
        assertTrue(needsPageRecovery(root))
        assertTrue(runCatching { files.read("d","a") }.isFailure)
        assertTrue(sentinel.delete())
        assertTrue(page("a").delete())
        assertEquals(original,files.read("d","a").scene)
        assertArrayEquals(before,page("a").readBytes())
        assertFalse(needsPageRecovery(root))
    }

    private class ProcessDeath : Error()
    @Test fun restartResolvesInterruptedAndCommittedSwitchesFromRoomToken() = test { db,files,dao ->
        for (phase in listOf("installed","committed")) {
            val editor = PageEdits(db,files) { if (it == phase) throw ProcessDeath() }
            val result = runCatching { editor.margins(0,"d",dao.pages("d"),null,ratios) }
            assertTrue(result.exceptionOrNull() is ProcessDeath)
            assertTrue(needsPageRecovery(root))
            recoverLibrary(root,db)
            recoverLibrary(root,db)
            assertFalse(needsPageRecovery(root))
            val expected = if (phase=="installed") 300f else 750f
            assertEquals(expected,dao.pages("d").first().totalW,0f)
            assertEquals(expected,files.read("d","a").scene!!.width,0f)
        }
    }

    @Test fun unlinkRewritesAllGenerationsAndRollsBackOnFailureEvenInTrash() = test { db,files,dao ->
        val pdf = doc.copy(id="pdf",type="PDF_DOCUMENT")
        dao.importPdf(pdf,listOf(first.copy(id="orig",documentId=pdf.id,sourcePdfPageIndex=0)))
        val card = ExcerptCardElement("card",shape.frame,-1,17,"link",.26f,"snap.png","pdf","pdf")
        val scene = original.copy(elements=listOf(card))
        files.save("d",scene)
        files.save("d",scene)
        val ref = card.link("d","a")
        dao.updateNote(ref,"保留")
        val rollback = PageEdits(db,files) { if (it=="metadata") throw IOException() }
        assertTrue(runCatching { rollback.unlink(0,ref,true) }.isFailure)
        assertEquals("保留",dao.link("link")!!.note)
        assertEquals(scene,files.read("d","a").scene)
        dao.updateDoc(dao.document("d")!!.copy(trashedAt=100L))
        val editor = PageEdits(db,files)
        editor.unlink(0,ref,false)
        assertTrue(dao.links().isEmpty())
        assertEquals(card.asImage(),files.read("d","a").scene!!.elements.single())
        assertEquals(card.asImage(),PageCodec.decode(page("a",".bak").readBytes()).elements.single())
        files.reconcileNotes("d",listOf("a"))
        assertTrue(dao.links().isEmpty())
        files.save("d",scene)
        assertEquals("",dao.link("link")!!.note)
        val change = editor.unlink(0,ref,true)!!
        assertEquals(false,change.annotations["a"])
        assertTrue(files.read("d","a").scene!!.elements.isEmpty())
        assertTrue(PageCodec.decode(page("a",".bak").readBytes()).elements.isEmpty())
        assertNull(editor.unlink(0,ref,true))
    }
}
