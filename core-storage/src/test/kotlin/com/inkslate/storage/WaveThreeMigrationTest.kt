package com.inkslate.storage

import androidx.room.Room
import java.io.File
import java.util.zip.ZipInputStream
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
class WaveThreeMigrationTest {
    // Produced with the real Wave 2 Room builder at 1eca589. No SQL reconstruction.
    @Test fun oldRoomFileKeepsFoldersSparsePagesTagsLinksFtsAndRestoreMarker() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val file = context.getDatabasePath("populated.db")
        file.parentFile!!.mkdirs()
        ZipInputStream(checkNotNull(javaClass.getResourceAsStream("/wave3/room-v3.zip"))).use { input ->
            assertEquals("room-v3.db",input.nextEntry.name)
            file.outputStream().use { input.copyTo(it) }
            assertNull(input.nextEntry)
        }
        context.openOrCreateDatabase(file.name,0,null).use { assertEquals(3,it.version) }
        repeat(2) {
            val library = Room.databaseBuilder(context,Library::class.java,file.name)
                .withLibraryMigrations().allowMainThreadQueries().build()
            try {
                val db = library.openHelper.writableDatabase
                val dao = library.dao()
                assertEquals(6,db.version)
                assertTrue(dao.allPages().none { it.bookmarked })
                assertEquals(2,dao.allFolders().size)
                assertEquals(FolderEntity("folder","root","单元"),dao.allFolders().single { it.id=="folder" })
                assertEquals(setOf("gone","book","pdf"),dao.documentIds().toSet())
                assertEquals("folder",dao.document("book")!!.folderId)
                assertTrue(dao.document("book")!!.favorite)
                assertEquals(999L,dao.document("gone")!!.trashedAt)
                assertEquals(listOf(0,4),dao.pages("book").map { it.pageIndex })
                assertEquals(0,dao.pages("pdf").single().sourcePdfPageIndex)
                assertEquals(listOf(TagEntity("tag","常用")),dao.allTags())
                assertEquals(listOf(DocumentTagCrossRef("book","tag")),dao.allAssignments())
                assertEquals(ExcerptLinkEntity("clip","book","first","pdf",0,.1f,.2f,.7f,.9f,777L),dao.links().single())
                assertEquals("oldrestore",dao.marker())
                assertEquals(setOf("文本框","PDF原文"),dao.global("银杏").map { it.kind }.toSet())
                db.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
                db.query("SELECT COUNT(*) FROM documents WHERE createdAt>0 AND updatedAt>=createdAt " +
                    "AND defaultBackgroundAsset IS NULL AND defaultBackgroundMode='FILL'").use {
                    assertTrue(it.moveToFirst())
                    assertEquals(3,it.getInt(0))
                }
                db.query("SELECT COUNT(*) FROM pages WHERE backgroundAssetName IS NULL AND backgroundMode='FILL'").use {
                    assertTrue(it.moveToFirst())
                    assertEquals(4,it.getInt(0))
                }
                println("UPGRADE v3->${db.version} pass=${it+1} docs=${dao.allDocs()} pages=${dao.allPages()} fts=${dao.global("银杏")}")
            } finally { library.close() }
        }
        val out = File("../build/reports/v1.2.0-rc1/samples/storage").apply { mkdirs() }
        file.copyTo(out.resolve("from-v3-room-v6.db"),overwrite=true)
        Unit
    }
}
