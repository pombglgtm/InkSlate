package com.inkslate.storage

import androidx.room.Room
import java.io.File
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BookmarkStorageTest {
    private val app = RuntimeEnvironment.getApplication()
    private val out = File("../build/reports/v1.2.0-rc1/samples/storage").apply { mkdirs() }
    private fun fixture(name: String) = checkNotNull(javaClass.getResourceAsStream("/study/$name"))

    // Synthetic database and unmodified library archive produced by v1.0.0 (eee0c2e).
    @Test fun populatedV4RetainsSparsePagesFtsAndLinksThroughUpgradeAndReopen() = runBlocking {
        val file = app.getDatabasePath("study.db")
        file.parentFile!!.mkdirs()
        ZipInputStream(fixture("room-v4.zip")).use { zip ->
            assertEquals("room-v4.db",zip.nextEntry.name)
            file.outputStream().use { zip.copyTo(it) }
            assertNull(zip.nextEntry)
        }
        app.openOrCreateDatabase(file.name,0,null).use { assertEquals(4,it.version) }
        repeat(2) { pass ->
            val db = Room.databaseBuilder(app,Library::class.java,file.name).withLibraryMigrations()
                .allowMainThreadQueries().build()
            try {
                val dao = db.dao()
                val sql = db.openHelper.writableDatabase
                assertEquals(6,sql.version)
                assertEquals(2,dao.allFolders().size)
                assertEquals(3,dao.allDocs().size)
                assertTrue(dao.document("book")!!.favorite)
                assertEquals(listOf(0,4),dao.pages("book").map { it.pageIndex })
                assertEquals(0,dao.firstPage("pdf")!!.sourcePdfPageIndex)
                assertEquals(listOf(DocumentTagCrossRef("book","tag")),dao.allAssignments())
                assertEquals("clip",dao.links().single().excerptId)
                assertEquals(setOf("文本框","PDF原文"),dao.global("银杏").map { it.kind }.toSet())
                assertEquals("oldrestore",dao.marker())
                sql.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
                sql.query("SELECT COUNT(*) FROM pages WHERE bookmarked=0").use {
                    assertTrue(it.moveToFirst())
                    assertEquals(4,it.getInt(0))
                }
                println("v4->${sql.version} pass=$pass pages=${dao.allPages()}")
            } finally { db.close() }
        }
        file.copyTo(out.resolve("room-v6.db"),overwrite=true)
        Unit
    }

    @Test fun oldArchiveDefaultsToFalseAndNewBookmarksFollowPagesAcrossFullAndSingleRestore() = runBlocking {
        val old = out.resolve("library-v1.0.0.zip")
        fixture(old.name).use { stream -> old.outputStream().use { stream.copyTo(it) } }
        fun metadata(file: File) = ZipFile(file).use { zip ->
            zip.getInputStream(zip.getEntry("manifest.json")).bufferedReader().readText()
        }
        assertFalse("bookmarked" in metadata(old))
        val db = Room.inMemoryDatabaseBuilder(app,Library::class.java).allowMainThreadQueries().build()
        try {
            val dao = db.dao()
            val store = PageFiles(AtomicPageFileStore(app.filesDir),dao)
            val archive = LibraryBackup(app.filesDir,db,store,{ _,_,_ -> error("unexpected PDF") })
            old.inputStream().use { assertEquals(BackupType.FULL_LIBRARY,archive.restore(it,true)) }
            val rows = dao.pages("doc")
            assertEquals(listOf(false,false),rows.map { it.bookmarked })
            assertEquals("p",dao.global("保留").single().pageId)
            assertEquals(0,dao.setBookmark("other","p",true))
            assertEquals(1,dao.setBookmark("doc","p",true))
            val marked = listOf(rows[0].copy(bookmarked=true),rows[1])
            assertEquals(marked,dao.pages("doc"))
            // A stale reorder must never overwrite the bookmark.
            assertTrue(runCatching { dao.applyPlan("doc",rows,rows.take(1)) }.isFailure)
            val moved = marked.reversed().mapIndexed { i,page -> page.copy(pageIndex=i) }
            dao.applyPlan("doc",marked,moved)
            val full = out.resolve("bookmarks-all.zip")
            val one = out.resolve("bookmarks-one.zip")
            archive.export(full)
            archive.export(one,"doc")
            for (file in listOf(full,one)) {
                val pages = archiveJson.decodeFromString<BackupManifest>(metadata(file)).pages
                assertEquals(moved,pages.sortedBy { it.pageIndex })
            }
            assertEquals(1,dao.setBookmark("doc","p",false))
            full.inputStream().use { assertEquals(BackupType.FULL_LIBRARY,archive.restore(it,true)) }
            assertEquals(moved,dao.pages("doc"))
            one.inputStream().use { assertEquals(BackupType.SINGLE_DOCUMENT,archive.restore(it,false)) }
            val copy = dao.documentIds().single { it!="doc" }
            val imported = dao.pages(copy)
            assertTrue(imported.none { it.id=="p" || it.id=="q" })
            assertEquals(listOf(false,true),imported.map { it.bookmarked })
            assertEquals(moved.map { it.backgroundAssetName },imported.map { it.backgroundAssetName })
            assertEquals(setOf("p",imported.last().id),dao.global("保留").map { it.pageId }.toSet())
            archive.export(out.resolve("bookmarks-readback.zip"))
            println("Original=${dao.pages("doc")} remapped=$imported")
        } finally { db.close() }
    }
}
