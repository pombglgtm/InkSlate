package com.inkslate.notes

import android.net.Uri
import com.inkslate.canvas.*
import com.inkslate.storage.*
import java.io.File
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class StudyArchiveTest : StudyFixture() {
    @Test fun realSourceAndCardSurviveFullSingleAndSourceFreeCopiesWithIndependentNotes() {
        val pdf = openPdf()
        val source = pdf.book!!
        val styles = MarginRatios(.3f,.5f,.5f,.3f,PageTemplate.RULED)
        pdf.margins(pdf.pages.first(),true,styles)
        settled()
        pdf.toggleBookmark()
        settled()
        val ref = capture(pdf,Bounds(.1f,.15f,.8f,.45f))
        val note = space.visible.last()
        val doc = note.book!!
        note.margins(note.pages.first(),false,styles.copy(pattern=PageTemplate.GRID))
        settled()
        val card = note.active!!.scene.cards.single()
        val memo = "摘录%_ · 𠀋" + "复".repeat(492)
        assertEquals(500,memo.codePointCount(0,memo.length))
        pdf.editNote(ref)
        val draft = pdf.rich!!.noteDraft!!
        draft.change(memo)
        pdf.finishNote(draft)
        settled()
        space.stop(5000)
        val archive = LibraryBackup(app.filesDir,app.library,app.store,::extractArchivePdf)
        val folder = File("../build/reports/v1.2.0-rc1/samples/selection").apply { mkdirs() }
        fun save(name: String,single: String?=null): File {
            val file = File(folder,"$name.zip")
            runBlocking { archive.export(file,single) }
            ZipFile(file).use { bytes ->
                val original = bytes.getEntry("documents/${source.id}/source.pdf")
                if (single == null) {
                    val stored = File(app.filesDir,"documents/${source.id}/source.pdf")
                    assertArrayEquals(stored.readBytes(),bytes.getInputStream(original).use { it.readBytes() })
                } else assertNull(original)
            }
            return file
        }
        val full = save("library-with-pdf")
        val clipped = save("notebook-with-link",doc.id)
        val expected = runBlocking { dao.allPages() }.associateBy { it.id }
        val link = ref.copy(note=memo)
        assertEquals(link,runBlocking { dao.link(ref.excerptId) })
        space.unlink(link,true)
        settled()
        assertTrue(note.active!!.scene.cards.isEmpty())
        space.restore(Uri.fromFile(full))
        await { space.confirmRestore != null || !home.busy }
        assertNotNull(home.message,space.confirmRestore)
        space.confirmRestore!!.complete(true)
        settled()
        assertTrue(space.tabs.isEmpty())
        assertEquals(expected,runBlocking { dao.allPages() }.associateBy { it.id })
        assertEquals(listOf(link),runBlocking { dao.links() })
        home.open(source)
        settled()
        val restored = space.current!!
        assertEquals(1080f,restored.pages.first().totalW,0f)
        assertTrue(restored.pages.first().bookmarked)
        await { restored.document!!.excerptCount==1 }
        assertEquals(memo,runBlocking { restored.search("%_") }.single { it.excerptId != null }.snippet)
        space.openCard(link)
        settled()
        assertEquals(card,space.current!!.active!!.scene.cards.single())
        space.restore(Uri.fromFile(clipped))
        settled()
        val copy = runBlocking { dao.links() }.single { it.excerptId != ref.excerptId }
        assertNotEquals(doc.id,copy.targetDocId)
        assertEquals(source.id,copy.sourceDocId)
        assertEquals(memo,copy.note)
        runBlocking {
            dao.updateNote(copy,"副本")
            assertEquals(memo,dao.link(ref.excerptId)!!.note)
            assertEquals(expected.getValue(ref.targetPageId).margins,dao.pages(copy.targetDocId).single().margins)
        }
        save("library-plus-copy")

        // Remove only documents in this isolated test application and import without the source.
        for (id in listOf(doc.id,source.id,copy.targetDocId)) {
            home.remove(id,false)
            settled()
            home.purge(id,false)
            settled()
        }
        assertTrue(runBlocking { dao.allDocs() }.isEmpty())
        space.restore(Uri.fromFile(clipped))
        settled()
        assertTrue(runBlocking { dao.links() }.isEmpty())
        home.open(runBlocking { dao.allDocs() }.single())
        settled()
        val alone = space.current!!
        val detached = alone.active!!.scene.cards.single()
        assertEquals("",detached.sourceDocId)
        assertEquals(memo,detached.detachedNote)
        assertEquals(card.frame,detached.frame)
        space.follow(alone,detached)
        settled()
        assertEquals(memo,alone.rich!!.detachedNote)
        save("notebook-offline",alone.book!!.id)
    }
}
