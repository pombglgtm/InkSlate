package com.inkslate.storage

import android.content.Context
import androidx.room.Room
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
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
class MigrationTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private fun open() = Room.databaseBuilder(context, Library::class.java, "old.db")
        .withLibraryMigrations().allowMainThreadQueries().build()

    private inline fun Library.use(block: (Library) -> Unit) {
        try { block(this) } finally { close() }
    }

    @Test fun failedPlanRollsBackParkedOrdinalsAndDeletedText() = runBlocking {
        open().use { library ->
            val dao = library.dao()
            val doc = DocumentEntity("pdf", null, "PDF", "PDF", 600f, 700f, "BLANK", "PDF_DOCUMENT")
            val page = PageEntity("a", doc.id, 0, 600f, 700f, "BLANK", 0)
            val other = page.copy(documentId = "other", id = "taken")
            dao.importPdf(doc, listOf(page))
            dao.importPdf(doc.copy(id = "other"), listOf(other))
            dao.indexPage(page, "Before")
            val conflict = page.copy(id = other.id, sourcePdfPageIndex = null)
            assertTrue(runCatching { dao.applyPlan(doc.id, listOf(page), listOf(conflict)) }.isFailure)
            assertEquals(listOf(page), dao.pages(doc.id))
            assertEquals("a", dao.search(doc.id, "Before").single().pageId)
            val draft = conflict.copy(id = "draft")
            val next = listOf(draft, page.copy(pageIndex = 1))
            dao.applyPlan(doc.id, listOf(page), next)
            assertTrue(runCatching { dao.applyPlan(doc.id, listOf(page), listOf(draft)) }.isFailure)
            assertEquals(next, dao.pages(doc.id))
        }
    }

    @Test fun populatedV1ReopensWithStableIdsAndLiteralSearch() = runBlocking {
        val spec = JSONObject(File("schemas/com.inkslate.storage.Library/1.json").readText())
            .getJSONObject("database")
        context.openOrCreateDatabase("old.db", 0, null).use { db ->
            val tables = spec.getJSONArray("entities")
            for (i in 0 until tables.length()) {
                val table = tables.getJSONObject(i)
                fun execute(obj: JSONObject) = db.execSQL(obj.getString("createSql")
                    .replace("\${TABLE_NAME}", table.getString("tableName")))
                execute(table)
                table.optJSONArray("indices")?.let { a ->
                    for (j in 0 until a.length()) execute(a.getJSONObject(j))
                }
            }
            val setup = spec.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
            db.execSQL("INSERT INTO folders VALUES ('f',NULL,'旧文件夹')")
            db.execSQL("INSERT INTO documents VALUES ('d','f','M1','A4',840,1188,'GRID','NOTE',1,NULL)")
            db.execSQL("INSERT INTO pages VALUES ('kept','d',3,840,1188,'GRID',NULL)")
            db.version = 1
        }
        val first = PageEntity("a", "pdf", 0, 600f, 700f, "BLANK", 0)
        val second = first.copy(id = "b", pageIndex = 1, sourcePdfPageIndex = 1)
        val rows = listOf(first, second)
        val doc = DocumentEntity("pdf", null, "PDF", "PDF", 600f, 700f, "BLANK", "PDF_DOCUMENT")
        open().use { library ->
            val dao = library.dao()
            val migrated = dao.allDocs().single()
            assertTrue(migrated.createdAt > 0 && migrated.updatedAt == migrated.createdAt)
            assertNull(migrated.defaultBackgroundAsset)
            assertEquals("kept", dao.pages("d").single().id)
            dao.importPdf(doc, rows)
            dao.indexPage(first, "第一段 线性代数，例题 + - * OR \"Hi\"")
            dao.indexPage(second, "other text")
            val other = first.copy(id = "c", documentId = "other")
            dao.importPdf(doc.copy(id = "other"), listOf(other))
            dao.indexPage(other, "线性代数，例题")
            dao.applyPlan("pdf", rows, listOf(second.copy(pageIndex = 0), first.copy(pageIndex = 1)))
        }
        open().use { library ->
            val dao = library.dao()
            val db = library.openHelper.writableDatabase
            assertEquals(6, db.version)
            assertTrue(dao.allPages().none { it.bookmarked })
            db.query("SELECT title, favorite, folderId FROM documents WHERE id='d'").use {
                assertTrue(it.moveToFirst())
                assertEquals("M1", it.getString(0))
                assertEquals(1, it.getInt(1))
                assertEquals("f", it.getString(2))
            }
            assertEquals(PageEntity("kept", "d", 3, 840f, 1188f, "GRID"), dao.pages("d").single())
            val after = dao.pages("pdf")
            assertEquals(listOf("b", "a"), after.map { it.id })
            for (query in listOf("性代", "数，例", "+ - * OR", "\"hi\"")) {
                val match = dao.search("pdf", query).single()
                assertEquals("a", match.pageId)
                assertEquals(0, match.sourcePdfPageIndex)
                assertTrue(match.snippet.contains("线性"))
            }
            assertTrue(dao.search("pdf", "' OR 1=1").isEmpty())
            dao.applyPlan("pdf", after, after.take(1))
            dao.indexPage(first, "stale")
            assertEquals(listOf("b"), dao.indexed("pdf"))
            assertEquals("c", dao.search("other", "性代").single().pageId)
            dao.deleteDocument("other")
            assertTrue(dao.indexed("other").isEmpty())
        }
    }
}
