package com.inkslate.storage

import androidx.room.Room
import com.inkslate.canvas.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class AnnotationSearchTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val file = AtomicPageFileStore(context.filesDir)
    private val book = DocumentEntity("doc",null,"笔记","A4",595f,842f,"BLANK","PDF_DOCUMENT")
    private val page = PageEntity("page",book.id,0,595f,842f,"BLANK",0)
    private val text = TextElement("first",Bounds(-200f,10f,200f,180f),-1,0,"- [ ] 学习 + OR * 数学")
    private val scene = PageScene(page.id,595f,842f,listOf(text,text.copy(id="second",markdownText="**中英** test")))
    private fun open() = Room.databaseBuilder(context, Library::class.java, "paper.db")
        .addMigrations(LIBRARY_1_2).allowMainThreadQueries().build()

    @Test fun inkAndSourceIndexAreIndependentAndEditsUndoAndRemovalSurviveReopen() = runBlocking {
        val db = open()
        try {
            val dao = db.dao()
            dao.importPdf(book,listOf(page))
            val notes = PageFiles(file,dao)
            notes.save(book.id,scene)
            assertTrue(dao.indexed(book.id).isEmpty())
            dao.indexPage(page,"PDF 数学")
            assertEquals(listOf("page"),dao.indexed(book.id))
            assertEquals(setOf(null,0),dao.search(book.id,"数学").map { it.textIndex }.toSet())
            assertEquals(1,dao.search(book.id,"中英").single().textIndex)
            assertEquals(0,dao.search(book.id,"+ OR *").single().textIndex)
            assertTrue(dao.search("other","学习").isEmpty())
            val pane = DocumentPaneSession(book.id,scene)
            pane.updateElement(text.toggle(0))
            notes.save(book.id,pane.scene)
            assertTrue(dao.search(book.id,"[ ]").isEmpty())
            assertEquals("page",dao.search(book.id,"[x]").single().pageId)
            pane.undo()
            notes.save(book.id,pane.scene)
            assertTrue(dao.search(book.id,"[x]").isEmpty())
            pane.selectOnly("first")
            pane.deleteSelection()
            notes.save(book.id,pane.scene)
            assertEquals(0,dao.search(book.id,"中英").single().textIndex)
            assertTrue(dao.search(book.id,"学习").isEmpty())
        } finally { db.close() }
        val fresh = open()
        try {
            val dao = fresh.dao()
            assertEquals("page",dao.search(book.id,"Test").single().pageId)
            assertNull(dao.search(book.id,"数学").single().textIndex)
            dao.applyPlan(book.id,listOf(page),listOf(page.copy(id="fresh",sourcePdfPageIndex=null)))
            PageFiles(file,dao).save(book.id,scene)
            assertTrue(dao.search(book.id,"test").isEmpty())
            assertTrue(dao.indexed(book.id).isEmpty())
        } finally { fresh.close() }
    }

    @Test fun reconcilesFileSavedJustBeforeInterruptedIndexAndDamagedMainRecovery() = runBlocking {
        val db = open()
        try {
            val dao = db.dao()
            dao.create(book.copy(type="INFINITE_CANVAS"),page.copy(sourcePdfPageIndex=null))
            val store = PageFiles(file,dao)
            store.save(book.id,scene)
            file.write(book.id,scene.copy(elements=listOf(text.copy(markdownText="替代项"))))
            store.reconcileNotes(book.id,listOf(page.id))
            assertEquals(0,dao.search(book.id,"替代").single().textIndex)
            assertTrue(dao.search(book.id,"数学").isEmpty())
            context.filesDir.resolve("documents/doc/pages/page.bin").writeBytes(byteArrayOf(1,2,3))
            store.reconcileNotes(book.id,listOf(page.id))
            assertTrue(dao.search(book.id,"替代").isEmpty())
            assertEquals(0,dao.search(book.id,"数学").single().textIndex)
        } finally { db.close() }
    }

    @Test fun tenThousandOriginalPagesCheckOnlyActualFilesAndIndexedNotes() = runBlocking {
        val db = open()
        try {
            val dao = db.dao()
            val pages = List(10000) { i -> page.copy(id="p$i",pageIndex=i,sourcePdfPageIndex=i) }
            dao.importPdf(book,pages)
            dao.indexPage(pages[0],"source")
            val dir = context.filesDir.resolve("documents/doc/pages")
            dir.mkdirs()
            listOf(".bin",".bin.bak",".bin.recovery.bin",".bin.recovery.bin.bak").forEachIndexed { i,suffix ->
                dir.resolve("p$i$suffix").writeBytes(PageCodec.encode(scene.copy(pageId="p$i")))
            }
            dir.resolve("p5.bin.tmp").writeBytes(PageCodec.encode(scene.copy(pageId="p5")))
            dao.indexNotes(book.id,"p9999",listOf("obsolete"))
            val count = PageFiles(file,dao).reconcileNotes(book.id,pages.map { it.id })
            assertEquals(5,count)
            assertEquals(listOf("p0","p1","p2","p3"),dao.search(book.id,"学习").map { it.pageId })
            assertTrue(dao.search(book.id,"obsolete").isEmpty())
            assertEquals(listOf("p0"),dao.indexed(book.id))
        } finally { db.close() }
    }
}
