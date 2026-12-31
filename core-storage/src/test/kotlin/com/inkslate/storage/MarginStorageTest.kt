package com.inkslate.storage

import android.graphics.Bitmap
import androidx.room.Room
import com.inkslate.canvas.*
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.serialization.encodeToString
import java.io.File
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
class MarginStorageTest {
    private val app = RuntimeEnvironment.getApplication()
    private val out = File("../build/reports/v1.2.0-rc1/samples/storage").apply { mkdirs() }
    private fun fixture(file: String) = requireNotNull(javaClass.getResourceAsStream("/study/$file"))

    @Test fun archivedV5UpgradesWithoutChangingLinksBookmarksOrTextOnReopen() = runBlocking {
        val file = app.getDatabasePath("margins.db")
        file.parentFile!!.mkdirs()
        ZipInputStream(fixture("room-v5.zip")).use { zip ->
            assertEquals("room-v5.db",zip.nextEntry.name)
            file.outputStream().use { zip.copyTo(it) }
            assertNull(zip.nextEntry)
        }
        app.openOrCreateDatabase(file.name,0,null).use {
            assertEquals(5,it.version)
            it.execSQL("UPDATE pages SET bookmarked=1 WHERE pageIndex=4")
        }
        file.copyTo(out.resolve("before-v5.db"),overwrite=true)
        repeat(2) {
            val room = Room.databaseBuilder(app,Library::class.java,file.name)
                .withLibraryMigrations().allowMainThreadQueries().build()
            try {
                val sql = room.openHelper.writableDatabase
                assertEquals(6,sql.version)
                val dao = room.dao()
                assertEquals(2,dao.allFolders().size)
                assertEquals(3,dao.allDocs().size)
                assertEquals(listOf(false,true),dao.pages("book").map { it.bookmarked })
                assertEquals("clip",dao.links().single().excerptId)
                assertEquals(setOf("文本框","PDF原文"),dao.global("银杏").map { it.kind }.toSet())
                assertEquals(listOf(DocumentTagCrossRef("book","tag")),dao.allAssignments())
                sql.query("SELECT COUNT(*) FROM pages WHERE marginLeft=0 AND marginRight=0 AND marginTop=0 AND marginBottom=0 AND marginTemplate='BLANK'").use {
                    assertTrue(it.moveToFirst())
                    assertEquals(4,it.getInt(0))
                }
                sql.query("SELECT note FROM excerpt_links").use {
                    assertTrue(it.moveToFirst())
                    assertEquals("",it.getString(0))
                }
                sql.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
            } finally { room.close() }
        }
        file.copyTo(out.resolve("after-v6.db"),overwrite=true)
        Unit
    }
    private suspend fun database(block: suspend (Library,PageFiles,LibraryBackup)->Unit) {
        val db = Room.inMemoryDatabaseBuilder(app,Library::class.java).allowMainThreadQueries().build()
        try {
            val store = PageFiles(AtomicPageFileStore(app.filesDir),db.dao())
            val archive = LibraryBackup(app.filesDir,db,store,{ _,rows,consume ->
                rows.forEach { consume(it,"合成资料") }
            })
            block(db,store,archive)
        } finally { db.close() }
    }

    @Test fun bothOldReleasesRestoreWithOriginalBoundsAndNoMarginTexture() = runBlocking {
        database { db,store,archive ->
            for (version in listOf("1.0.0","1.1.0")) {
                val zip = out.resolve("library-v$version.zip")
                fixture(zip.name).use { bytes -> zip.outputStream().use { bytes.copyTo(it) } }
                ZipFile(zip).use { file ->
                    assertFalse(file.getInputStream(file.getEntry("manifest.json")).bufferedReader().readText().contains("marginLeft"))
                }
                zip.inputStream().use { archive.restore(it,true) }
                val rows = db.dao().pages("doc")
                assertEquals(if (version=="1.0.0") listOf("p","q") else listOf("q","p"),rows.map { it.id })
                for (row in rows) {
                    assertEquals(listOf(0f,0f,0f,0f),listOf(row.marginLeft,row.marginRight,row.marginTop,row.marginBottom))
                    assertEquals("BLANK",row.marginTemplate)
                    assertEquals(row.width,store.read("doc",row.id).scene!!.width)
                }
                assertEquals("p",db.dao().global("保留").single().pageId)
            }
        }
    }

    private val pdf = DocumentEntity("origin",null,"原文","PDF",200f,300f,"BLANK","PDF_DOCUMENT")
    private val source = PageEntity("src",pdf.id,0,200f,300f,"BLANK",0)
    private val note = DocumentEntity("book",null,"引用","A4",600f,800f,"BLANK","PAGED_NOTEBOOK")
    private val sheet = PageEntity("sheet",note.id,0,600f,800f,"BLANK",marginLeft=100f,marginRight=150f,
        marginTop=20f,marginBottom=40f,marginTemplate="DOTTED")
    private val message = "水位_50% 晴" + "灯".repeat(492)
    private suspend fun populate(dao: LibraryDao,store: PageFiles): PageScene {
        dao.importPdf(pdf,listOf(source))
        app.filesDir.resolve("documents/origin").mkdirs()
        app.filesDir.resolve("documents/origin/source.pdf").writeText("synthetic source for injected text extraction")
        dao.create(note,sheet)
        val image = ImageAssets(app.filesDir,note.id).store(Bitmap.createBitmap(60,40,Bitmap.Config.ARGB_8888))
        val card = ExcerptCardElement("card",Bounds(150f,30f,215f,110f),-1,0,"clip",.12f,image.name,
            "原文",pdf.id,0,Bounds(.2f,.3f,.4f,.7f),10L)
        val scene = PageScene(sheet.id,850f,860f,listOf(card))
        store.save(note.id,scene)
        val link = dao.link("clip")!!
        dao.clearLinks(sheet.id)
        dao.insertLink(link.copy(note=message))
        return scene
    }

    @Test fun saveAndSearchReconciliationNeverClearAnEditedNote() = runBlocking {
        database { db,store,_ ->
            val scene = populate(db.dao(),store)
            store.save(note.id,scene)
            assertEquals(message,db.dao().link("clip")!!.note)
            store.reconcileNotes(note.id,listOf(sheet.id))
            assertEquals(message,db.dao().link("clip")!!.note)
        }
    }

    @Test fun singleAndFullBackupRoundTripIncludeExternalNotesAndAllFourMargins() = runBlocking {
        database { db,store,archive ->
            val dao = db.dao()
            val scene = populate(dao,store)
            val full = out.resolve("margins-full.zip")
            val one = out.resolve("margins-one.zip")
            archive.export(full)
            archive.export(one,note.id)
            full.inputStream().use { archive.restore(it,true) }
            assertEquals(sheet,dao.pages(note.id).single())
            assertEquals(scene,store.read(note.id,sheet.id).scene)
            assertEquals(message,dao.links().single().note)
            one.inputStream().use { archive.restore(it,false) }
            val imported = dao.documentIds().single { it !in setOf(note.id,pdf.id) }
            val row = dao.pages(imported).single()
            assertEquals(sheet.copy(id=row.id,documentId=imported),row)
            val link = dao.links().single { it.targetDocId==imported }
            assertEquals(message,link.note)
            assertEquals(pdf.id,link.sourceDocId)
            assertEquals(row.id,link.targetPageId)
            assertNotEquals("clip",link.excerptId)
            assertEquals(link.excerptId,store.read(imported,row.id).scene!!.cards.single().excerptId)
            archive.export(out.resolve("margins-readback.zip"))
        }
    }
    @Test fun malformedMarginsTexturesAndNotesCannotDisplaceOriginals() = runBlocking {
        database { db,store,archive ->
            val dao = db.dao()
            val scene = populate(dao,store)
            val output = out.resolve("valid-before-rejection.zip")
            archive.export(output)
            val bytes = ZipFile(output).use { file ->
                file.entries().asSequence().associate { it.name to file.getInputStream(it).readBytes() }
            }
            val manifest = archiveJson.decodeFromString<BackupManifest>(bytes.getValue("manifest.json").decodeToString())
            val original = dao.allPages()
            val noteRows = dao.links()
            val pageBytes = app.filesDir.resolve("documents/book/pages/sheet.bin").readBytes()
            val bad = listOf(sheet.copy(marginLeft=-1f),sheet.copy(marginTop=1200.1f),
                sheet.copy(marginTemplate="CORNELL"),sheet.copy(marginTemplate="blank"),
                sheet.copy(width=90000f,marginRight=10001f)).map { row ->
                manifest.copy(pages=manifest.pages.map { if(it.id==sheet.id) row else it })
            } + manifest.copy(excerpt_links=noteRows.map { it.copy(note="x".repeat(501)) })
            for ((i,invalid) in bad.withIndex()) {
                val data = ByteArrayOutputStream()
                ZipOutputStream(data).use { zip ->
                    for ((name,raw) in bytes) {
                        zip.putNextEntry(ZipEntry(name))
                        zip.write(if (name=="manifest.json") archiveJson.encodeToString(invalid).encodeToByteArray() else raw)
                        zip.closeEntry()
                    }
                }
                val payload = data.toByteArray()
                if (i==2 || i==bad.lastIndex) out.resolve("rejected-$i.zip").writeBytes(payload)
                assertTrue("accepted $i",runCatching { archive.restore(payload.inputStream(),true) }.isFailure)
                assertEquals(original,dao.allPages())
                assertEquals(noteRows,dao.links())
                assertEquals(scene,store.read(note.id,sheet.id).scene)
                assertArrayEquals(pageBytes,app.filesDir.resolve("documents/book/pages/sheet.bin").readBytes())
            }
            assertEquals(PageTemplate.BLANK,sheet.copy(marginTemplate="OTHER").margins.pattern)
            assertEquals(500,message.length)
        }
    }
    @Test fun missingExternalSourceDetachesWithoutDroppingTheNoteOnRepeatImport() = runBlocking {
        database { db,store,archive ->
            populate(db.dao(),store)
            val single = out.resolve("external-note.zip")
            archive.export(single,note.id)
            val dao = db.dao()
            store.deleteDocuments {
                dao.wipeDocuments()
                listOf(note.id,pdf.id)
            }
            var input = single
            repeat(2) { run ->
                input.inputStream().use { archive.restore(it,false) }
                assertTrue(dao.links().isEmpty())
                val target = dao.documentIds().single()
                val row = dao.pages(target).single()
                val stored = store.read(target,row.id).scene!!
                val card = stored.cards.single()
                assertEquals("",card.sourceDocId)
                assertTrue("detached snapshot $run",PageCodec.encode(stored).decodeToString().contains(message))
                assertEquals(message,card.detachedNote)
                input = out.resolve("detached-$run.zip")
                archive.export(input,target)
                store.deleteDocuments {
                    dao.wipeDocuments()
                    listOf(target)
                }
            }
        }
    }

    @Test fun noteSearchFollowsThePhysicalSourceAndExcludesEitherTrashEndpoint() = runBlocking {
        database { db,store,_ ->
            val dao = db.dao()
            populate(dao,store)
            val result = dao.global("位_50%").single()
            assertEquals("摘录备注",result.kind)
            assertEquals(source.id,result.pageId)
            assertEquals(0,result.pageIndex)
            assertEquals(source.id,dao.search(pdf.id,"_50%").single().pageId)
            assertTrue(dao.global("位_51%").isEmpty())
            assertTrue(dao.search(note.id,"位_").isEmpty())
            for (doc in listOf(pdf,note)) {
                dao.updateDoc(doc.copy(trashedAt=10L))
                assertTrue(dao.global("%").isEmpty())
                assertTrue(dao.search(pdf.id,"_").isEmpty())
                dao.updateDoc(doc)
            }
        }
    }

    @Test fun savedCardDeletionAndUndoRestoreOnlyItsOwnNote() = runBlocking {
        database { db,store,_ ->
            val scene = populate(db.dao(),store)
            store.save(note.id,scene.copy(elements=emptyList()))
            assertTrue(db.dao().links().isEmpty())
            store.save(note.id,scene)
            assertEquals(message,db.dao().link("clip")!!.note)
        }
    }
    @Test fun limitCountsCodePointsAndDoesNotSplitNonBmpCharactersOrMixLiveNotes() = runBlocking {
        database { db,store,archive ->
            val dao = db.dao()
            val card = populate(dao,store).cards.single()
            val link = dao.links().single()
            val allowed = "𠀀".repeat(499) + "🌊"
            assertEquals(allowed,(allowed+"甲").excerptNotePrefix())
            assertEquals("",("\uD800").excerptNotePrefix())
            dao.updateNote(link,allowed)
            assertTrue(runCatching { dao.updateNote(link,allowed+"甲") }.isFailure)
            assertTrue(runCatching { card.copy(detachedNote=allowed) }.isFailure)
            val zip = out.resolve("non-bmp-500.zip")
            archive.export(zip)
            zip.inputStream().use { archive.restore(it,true) }
            assertEquals(allowed,dao.links().single().note)
            assertEquals(link.excerptId,dao.global("🌊").single().excerptId)
            assertEquals(link.excerptId,dao.search(pdf.id,"𠀀").single().excerptId)
        }
    }
}
