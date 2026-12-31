package com.inkslate.storage

import android.content.Context
import androidx.room.Room
import com.inkslate.canvas.*
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class CatalogTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val db by lazy { Room.databaseBuilder(context,Library::class.java,"catalog-test.db")
        .withLibraryMigrations().allowMainThreadQueries().build() }
    private val dao get() = db.dao()
    private val root get() = context.cacheDir
    private val files by lazy { PageFiles(AtomicPageFileStore(root),dao) }
    private val note = DocumentEntity("note","sub","词，题","A4",600f,800f,"BLANK")
    private val page = PageEntity("p",note.id,0,600f,800f,"BLANK")
    private val pdf = note.copy(id="pdf",folderId=null,type="PDF_DOCUMENT",paperSize="PDF")
    private val first = page.copy(id="one",documentId=pdf.id,sourcePdfPageIndex=0)
    private val second = first.copy(id="two",pageIndex=1,sourcePdfPageIndex=1)

    @Test fun transactionalMovesKeepBookMetadataAndRejectStaleSourcesAndTargets() = runBlocking {
        fixture()
        dao.insertFolder(FolderEntity("deep","sub","习题"))
        dao.insertFolder(FolderEntity("other",null,"另一门课"))
        dao.addTag(TagEntity("tag","重要"))
        dao.assign(DocumentTagCrossRef(note.id,"tag"))
        dao.favorite(note.id,true)
        val original = dao.document(note.id)!!
        val labels = dao.allAssignments()
        suspend fun reject(id: String,folder: Boolean,parent: String?,target: String?) {
            val before = dao.allFolders().toSet() to dao.allDocs().toSet()
            val failure = runCatching { dao.moveItem(id,folder,parent,target) }.exceptionOrNull()
            assertTrue("$id to $target: $failure",failure is IllegalArgumentException)
            assertEquals(before,dao.allFolders().toSet() to dao.allDocs().toSet())
        }
        assertFalse(dao.moveItem(note.id,false,"sub","sub"))
        assertFalse(dao.moveItem("root",true,null,null))
        for (invalid in listOf("root","sub","deep","missing")) reject("root",true,null,invalid)
        reject("missing",true,null,"other")
        reject("missing",false,null,"other")
        reject(note.id,false,"sub","missing")
        assertTrue(dao.moveItem(note.id,false,"sub",null))
        assertEquals(original.copy(folderId=null),dao.document(note.id))
        reject(note.id,false,"sub","other")
        assertTrue(dao.moveItem(note.id,false,null,"deep"))
        assertTrue(dao.moveItem("root",true,null,"other"))
        reject("other",true,null,"deep") // Was legal in the earlier list.
        reject("root",true,null,null)
        assertTrue(dao.moveItem("root",true,"other",null))
        assertEquals(original.copy(folderId="deep"),dao.document(note.id))
        assertEquals(listOf(page),dao.pages(note.id))
        assertEquals(listOf(first,second),dao.pages(pdf.id))
        assertEquals(labels,dao.allAssignments())
        dao.softDelete("other",true)
        reject(note.id,false,"deep","other")
        reject("root",true,null,"other")
        reject("other",true,null,"sub")
        dao.softDelete(note.id,false)
        reject(note.id,false,"deep",null)
    }

    @After fun close() { db.close() }

    private suspend fun fixture() {
        dao.insertFolder(FolderEntity("root",null,"书架"))
        dao.insertFolder(FolderEntity("sub","root","二级"))
        dao.create(note,page)
        dao.importPdf(pdf,listOf(first,second))
    }

    @Test fun nativeV2FromExportedSchemaPreservesFtsAndMetadata() {
        val spec = JSONObject(File("schemas/com.inkslate.storage.Library/2.json").readText()).getJSONObject("database")
        context.openOrCreateDatabase("catalog-test.db",0,null).use { sqlite ->
            val rows = spec.getJSONArray("entities")
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                fun create(obj: JSONObject) = sqlite.execSQL(obj.getString("createSql")
                    .replace("\${TABLE_NAME}",row.getString("tableName")))
                create(row)
                row.optJSONArray("indices")?.let { for (j in 0 until it.length()) create(it.getJSONObject(j)) }
            }
            val setup = spec.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) sqlite.execSQL(setup.getString(i))
            sqlite.execSQL("INSERT INTO folders VALUES ('f',NULL,'旧版')")
            sqlite.execSQL("INSERT INTO documents VALUES ('d','f','PDF','PDF',600,800,'BLANK','PDF_DOCUMENT',1,NULL)")
            sqlite.execSQL("INSERT INTO pages VALUES ('a','d',0,600,800,'BLANK',2)")
            sqlite.execSQL("INSERT INTO pdf_text VALUES ('d','a',2,'旧版','${tokens("旧版")}')")
            sqlite.version = 2
        }
        assertEquals(6,db.openHelper.writableDatabase.version)
        runBlocking {
            val migrated = dao.allDocs().single()
            assertTrue(migrated.createdAt > 0 && migrated.updatedAt == migrated.createdAt)
            assertNull(migrated.defaultBackgroundAsset)
            assertNull(dao.pages("d").single().backgroundAssetName)
            assertFalse(dao.pages("d").single().bookmarked)
            assertEquals("旧版",dao.allFolders().single().title)
            assertTrue(dao.allDocs().single().favorite)
            assertEquals("a",dao.global("旧版").single().pageId)
            assertEquals(2,dao.pages("d").single().sourcePdfPageIndex)
            assertTrue(dao.tags().first().isEmpty())
        }
    }

    @Test fun tagsFavoriteAndLiteralUnicodeSearchRespectTrashPurgeAndRootFallback() = runBlocking {
        fixture()
        dao.addTag(TagEntity("t","old"))
        dao.addTag(TagEntity("x","other"))
        dao.renameTag("t","词，题")
        dao.assign(DocumentTagCrossRef(note.id,"t"))
        val other = DocumentTagCrossRef(note.id,"x")
        dao.assign(other)
        dao.unassign(other)
        dao.favorite(note.id,true)
        val text = TextElement("t",Bounds(2f,4f,30f,45f),1,0,"**词，题** + - OR ' *")
        files.save(note.id,PageScene(page.id,600f,800f,listOf(text)))
        dao.indexPage(second,"词，题 + - OR ' *")
        assertEquals(setOf("标题","标签","文本框","PDF原文"),dao.global("词，题").map { it.kind }.toSet())
        assertEquals(2,dao.global("+ - OR ' *").size)
        assertTrue(dao.global("' OR 1=1").isEmpty())
        assertTrue(dao.notebooks().first().single { it.favorite }.id == note.id)
        dao.softDelete("root",true,123)
        assertTrue(dao.global("词，题").none { it.documentId == note.id })
        assertEquals(2,dao.trashFolders().first().size)
        assertEquals(note.id,dao.trash().first().single().id)
        assertTrue(dao.notebooks().first().none { it.favorite })
        dao.restoreItem("root",true)
        assertEquals("sub",dao.document(note.id)!!.folderId)
        assertEquals(3,dao.global("词，题").count { it.documentId == note.id })
        dao.softDelete("root",true,125)
        dao.restoreItem(note.id,false)
        assertNull(dao.document(note.id)!!.folderId)
        assertTrue(runCatching { dao.purge(note.id,false) }.isFailure)
        dao.deleteTag("t")
        assertTrue(dao.allAssignments().isEmpty())
        dao.softDelete(note.id,false)
        dao.softDelete(pdf.id,false)
        files.deleteDocuments { dao.purge(null,false) }
        assertFalse(root.resolve("documents/note").exists())
        assertTrue(dao.global("词，题").isEmpty())
        assertTrue(dao.allDocs().isEmpty() && dao.allFolders().isEmpty())
        assertTrue(dao.indexed(pdf.id).isEmpty() && dao.annotationPages(note.id).isEmpty())
    }

    @Test fun copiedCardDeleteUndoRedoAndSourceOrTargetRemovalKeepBothDirectionsClean() = runBlocking {
        fixture()
        val card = ExcerptCardElement("card",Bounds(10f,10f,100f,120f),-1,0,"eid",sourceDocId=pdf.id,
            sourcePageIndex=1,assetName="x.png",normalizedRect=Bounds(.1f,.2f,.6f,.8f))
        val pane = DocumentPaneSession(note.id,PageScene(page.id,600f,800f,listOf(card)))
        suspend fun save() = files.save(note.id,pane.scene)
        pane.selectOnly(card.id)
        pane.transform(duplicate=true)
        save()
        assertEquals(2,dao.backlinks(pdf.id,1).size)
        assertEquals(card.link(note.id,page.id),dao.link("eid"))
        pane.deleteSelection()
        save()
        assertEquals("eid",dao.links().single().excerptId)
        pane.undo()
        save()
        assertEquals(2,dao.links().size)
        pane.redo()
        save()
        assertEquals(1,dao.links().size)
        dao.applyPlan(pdf.id,listOf(first,second),listOf(first))
        save()
        assertTrue(dao.links().isEmpty())
        pane.updateElement(card.copy(sourcePageIndex=0))
        save()
        assertEquals(1,dao.links().size)
        dao.deletePage(note.id,page.id)
        assertTrue(dao.links().isEmpty())
        dao.insertPage(page)
        save()
        dao.softDelete(pdf.id,false)
        dao.purge(pdf.id,false)
        assertTrue(dao.links().isEmpty())
    }
}
