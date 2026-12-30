package com.inkslate.storage

import androidx.room.Room
import com.inkslate.canvas.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DocumentChangesTest {
    private val context = RuntimeEnvironment.getApplication()
    private val library = Room.inMemoryDatabaseBuilder(context,Library::class.java).allowMainThreadQueries().build()
    private val dao = library.dao()
    private val files = PageFiles(AtomicPageFileStore(context.filesDir),dao)
    private val doc = DocumentEntity("d",null,"新建","A4",600f,800f,"BLANK")
    private val page = PageEntity("p","d",0,600f,800f,"BLANK")
    @After fun close() = library.close()

    @Test fun onlyRealChangesAdvanceModificationTimeEvenInASingleClockTick() = runBlocking {
        dao.create(doc,page)
        suspend fun stored() = checkNotNull(dao.document("d"))
        val created = stored().createdAt
        assertTrue(created > 0)
        assertEquals(created,stored().updatedAt)
        var prior = created
        suspend fun changed(label: String) {
            val row = stored()
            println("DOCUMENT_CHANGE $label ${row.createdAt} ${row.updatedAt}")
            assertEquals(created,row.createdAt)
            assertTrue(label,row.updatedAt > prior)
            prior = row.updatedAt
        }
        dao.renameDocument("d","改名")
        changed("rename")
        files.save("d",PageScene("p",600f,800f,listOf(
            TextElement("t",Bounds(1f,2f,30f,40f),-1,0,"可搜索"))))
        changed("save")
        assertNotNull(files.read("d","p").scene)
        dao.indexNotes("d","p",emptyList())
        assertEquals(1,files.reconcileNotes("d",listOf("p")))
        assertEquals("p",dao.global("可搜索").single().pageId)
        dao.renameDocument("d","改名")
        assertEquals(prior,stored().updatedAt)
        dao.setTemplate("p","GRID")
        changed("paper")
        val first = dao.pages("d").single()
        val added = page.copy(id="q",pageIndex=1)
        dao.applyPlan("d",listOf(first),listOf(first,added))
        changed("add")
        val order = listOf(added.copy(pageIndex=0),first.copy(pageIndex=1))
        dao.applyPlan("d",listOf(first,added),order)
        changed("move")
        dao.applyPlan("d",order,listOf(first))
        changed("remove")
        assertTrue(runCatching { dao.applyPlan("d",order,listOf(first)) }.isFailure)
        assertEquals(prior,stored().updatedAt)
        dao.softDelete("d",false)
        dao.restoreItem("d",false)
        assertEquals(created,stored().createdAt)
        val pdf = doc.copy(id="pdf",paperSize="PDF",type="PDF_DOCUMENT")
        val source = page.copy(id="s",documentId="pdf",sourcePdfPageIndex=0)
        val imported = dao.importPdf(pdf,listOf(source))
        assertEquals(imported,dao.document("pdf"))
        assertTrue(imported.createdAt>0 && imported.createdAt==imported.updatedAt)
        files.index(files.generation,source,"课件")
        assertEquals(imported,dao.document("pdf"))
    }

    @Test fun verifiedRescueStillCountsAsASaveWithoutOverwritingTheDamagedPair() = runBlocking {
        dao.create(doc,page)
        val old = dao.document(doc.id)!!
        val damaged = context.filesDir.resolve("documents/d/pages").apply { mkdirs() }.resolve("p.bin")
        val backup = damaged.parentFile!!.resolve("p.bin.bak")
        damaged.writeText("torn")
        backup.writeText("broken backup")
        val revision = PageScene("p",600f,800f,listOf(
            TextElement("t",Bounds(1f,2f,100f,80f),-1,0,"复习笔记")))
        assertTrue(runCatching { files.save("d",revision) }.exceptionOrNull() is DamagedPageException)
        assertEquals(PageRead(revision,LoadStatus.RESCUED),files.read("d","p"))
        assertEquals("torn",damaged.readText())
        assertEquals("broken backup",backup.readText())
        val saved = dao.document(doc.id)!!
        assertEquals(old.createdAt,saved.createdAt)
        assertTrue(saved.updatedAt > old.updatedAt)
        assertEquals("p",dao.global("复习笔记").single().pageId)
        files.reconcileNotes("d",listOf("p"))
        assertEquals(saved,dao.document(doc.id))
    }

    @Test fun shelfUsesStableModificationCreationAndTitleOrderBeforeFiltering() = runBlocking {
        dao.insertFolder(FolderEntity("folder",null,"练习"))
        dao.addTag(TagEntity("tag","周末"))
        suspend fun note(id:String,title:String,created:Long,updated:Long,inFolder:Boolean) {
            dao.create(doc.copy(id=id,title=title,createdAt=created,updatedAt=updated,
                folderId=if(inFolder) "folder" else null,favorite=inFolder),
                page.copy(id="p-$id",documentId=id))
            if (inFolder) dao.assign(DocumentTagCrossRef(id,"tag"))
        }
        note("a","Blue",20,30,true)
        note("b","A4",10,50,false)
        note("c","Yellow",30,40,true)
        note("d","Blue",20,30,true)
        note("trash","1",40,60,false)
        dao.softDelete("trash",false)
        assertEquals(listOf("b","c","a","d"),dao.notebooks().first().map { it.id })
        val marked = dao.allAssignments().map { it.documentId }.toSet()
        val expected = mapOf(ShelfOrder.MODIFIED to listOf("b","c","a","d"),
            ShelfOrder.CREATED to listOf("c","a","d","b"),ShelfOrder.NAME to listOf("b","a","d","c"))
        for ((order,ids) in expected) {
            val rows = dao.notebooks(order).first()
            assertEquals(ids,rows.map { it.id })
            val subset = ids - "b"
            assertEquals(subset,rows.filter { it.folderId == "folder" }.map { it.id })
            assertEquals(subset,rows.filter { it.favorite }.map { it.id })
            assertEquals(subset,rows.filter { it.id in marked }.map { it.id })
        }
        dao.renameDocument("d","Zero")
        assertEquals("d",dao.notebooks().first().first().id)
        assertEquals("d",dao.notebooks(ShelfOrder.NAME).first().last().id)
    }
}
