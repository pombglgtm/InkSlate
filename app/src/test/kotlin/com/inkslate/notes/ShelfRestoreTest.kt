package com.inkslate.notes

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import com.inkslate.canvas.*
import com.inkslate.storage.*
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33],application=InkApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ShelfRestoreTest {
    private val app get() = RuntimeEnvironment.getApplication() as InkApplication
    private val dao get() = app.library.dao()
    private val disk get() = app.cacheDir.resolve("shelf-v4")
    private val docs = File("../build/reports/polish-w3/samples/shelf").apply { mkdirs() }
    private val archive get() = LibraryBackup(app.filesDir,app.library,app.store,::extractArchivePdf)
    private suspend fun restore(file: File) = file.inputStream().use { archive.restore(it,true) }
    private suspend fun image(id: String) = withTimeout(8_000) { app.covers.images(id).filterNotNull().first() }
    private val base = DocumentEntity("same",null,"归档","A4",600f,800f,"BLANK",PAGED_NOTEBOOK)
    private val first = PageEntity("one","same",0,600f,800f,"BLANK")
    private fun scene(color: Int) = PageScene("one",600f,800f,listOf(
        StrokeElement("line",BrushType.BALLPOINT,color,30f,1f,
            listOf(StrokePoint(50f,400f,1f,0f,0f,1),StrokePoint(550f,400f,1f,0f,0f,2)),1)
    ))
    private fun ink(image: Bitmap) = image.getPixel(image.width/2,image.height/2)
    @After fun close() = app.library.close()

    @Test fun tapeStatesReachTheShelfAndSurviveBothZipRestoresWithoutChangingLegacyInk() = runBlocking {
        val dir = File("../build/reports/v1.1-wave-b/samples/backup").apply { mkdirs() }
        val answer = scene(Color.BLACK)
        val tape = TapeElement("mask",Bounds(82f,362f,514f,438f),0xff51bbae.toInt(),2)
        val reveal = tape.copy(id="open",frame=tape.frame.move(Vec2(0f,145f)),
            style=TapeStyle.STRIPED,rotation=.17f,revealed=true)
        val covered = answer.copy(elements=answer.elements+listOf(tape,reveal))
        val opened = covered.copy(elements=answer.elements+listOf(tape.copy(revealed=true),reveal))
        dao.create(base,first)
        app.store.save(base.id,covered)
        val cover = image(base.id)
        assertEquals(tape.colorArgb,ink(cover))
        fun sample(name: String,bitmap: Bitmap) = dir.resolve(name+".png").outputStream().use {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,it))
        }
        sample("covered",cover)
        val full = dir.resolve("library.zip")
        val one = dir.resolve("single.zip")
        archive.export(full)
        archive.export(one,base.id)
        val archived = PageCodec.encode(covered)
        dir.resolve("page.bin").writeBytes(archived)
        app.store.save(base.id,opened)
        val exposed = image(base.id)
        assertTrue(Color.green(ink(exposed)) in 19..32)
        sample("revealed",exposed)
        assertEquals(BackupType.SINGLE_DOCUMENT,restore(one))
        val imported = (dao.documentIds().toSet()-base.id).single()
        val key = dao.firstPage(imported)!!.id
        assertEquals(covered.copy(pageId=key),app.store.read(imported,key).scene)
        assertTrue(cover.sameAs(image(imported)))
        assertEquals(opened,app.store.read(base.id,first.id).scene)
        assertEquals(BackupType.FULL_LIBRARY,restore(full))
        assertEquals(setOf(base.id),dao.documentIds().toSet())
        val after = checkNotNull(app.store.read(base.id,first.id).scene)
        assertEquals(covered,after)
        assertArrayEquals(archived,PageCodec.encode(after))
        assertTrue(cover.sameAs(image(base.id)))
        assertFalse(cover.isRecycled || exposed.isRecycled)
        sample("restored",image(base.id))
    }

    @Test fun actualRestoreRetiresSameIdAndOnlyInvalidatesTheImportedSingleBook() = runBlocking {
        val input = Bitmap.createBitmap(120,80,Bitmap.Config.ARGB_8888).apply { eraseColor(Color.CYAN) }
        val bytes = ByteArrayOutputStream().use { input.compress(Bitmap.CompressFormat.PNG,100,it); it.toByteArray() }
        val name = app.templates.import { bytes.inputStream() }.name
        val copy = app.templates.copyToDocument(name,base.id)
        val page = first.copy(backgroundAssetName=copy)
        dao.create(base.copy(defaultBackgroundAsset=copy),page)
        dao.create(base.copy(id="keep"),first.copy(documentId="keep",id="keep-1"))
        app.store.save(base.id,scene(Color.BLUE))
        val saved = dao.document(base.id)
        val full = docs.resolve("full.zip")
        val single = docs.resolve("one.zip")
        archive.export(full)
        archive.export(single,base.id)
        app.templates.delete(name)
        val another = app.templates.import { bytes.inputStream() }.name
        app.store.save(base.id,scene(Color.RED))
        // Even identical IDs and timestamps cannot legitimize stale pixels after a restore.
        dao.updateDoc(saved!!)
        val stale = image(base.id)
        val other = image("keep")
        assertEquals(Color.RED,ink(stale))
        assertEquals(2,disk.list()!!.size)
        val epoch = app.store.generation
        assertEquals(BackupType.FULL_LIBRARY,restore(full))
        assertTrue(disk.list()!!.isEmpty())
        assertNull(app.covers.cached("keep"))
        assertNull(app.covers.cached(base.id))
        assertTrue(app.store.generation > epoch)
        assertTrue(runCatching { app.store.save(epoch,base.id,scene(Color.RED)) }.isFailure)
        assertEquals(listOf(another),app.templates.names())
        assertEquals(saved,dao.document(base.id))
        assertEquals(page,dao.firstPage(base.id))
        assertFalse(stale.isRecycled)
        assertFalse(other.isRecycled)
        val restored = image(base.id)
        assertEquals(Color.BLUE,ink(restored))
        assertEquals(Color.CYAN,restored.getPixel(20,20))
        val untargeted = image("keep")
        val restoredEpoch = app.store.generation
        assertEquals(BackupType.SINGLE_DOCUMENT,restore(single))
        val imported = (dao.documentIds().toSet()-setOf("same","keep")).single()
        assertEquals(copy,dao.document(imported)?.defaultBackgroundAsset)
        assertEquals(copy,dao.firstPage(imported)?.backgroundAssetName)
        assertTrue(restored.sameAs(image(imported)))
        assertSame(restored,image(base.id))
        assertSame(untargeted,image("keep"))
        assertEquals(restoredEpoch,app.store.generation)

        withContext(Dispatchers.IO) {
            dao.softDelete(base.id,false)
            app.store.deleteDocuments { dao.purge(base.id,false) }
        }
        val original = disk.resolve("same.png")
        assertFalse(original.exists())
        // Simulate leftover bytes from an earlier generation of an otherwise unused ID.
        original.outputStream().use { assertTrue(stale.compress(Bitmap.CompressFormat.PNG,100,it)) }
        assertEquals(BackupType.SINGLE_DOCUMENT,restore(single))
        assertEquals(saved,dao.document(base.id))
        assertFalse(original.exists())
        assertSame(untargeted,image("keep"))
        assertEquals(Color.BLUE,ink(image(base.id)))
        assertEquals(Color.BLUE,ink(BitmapFactory.decodeFile(original.path)))
        original.copyTo(docs.resolve("restored-first.png"),overwrite=true)
        Unit
    }

    @Test fun realCommitWhileFirstSceneIsSuspendedCannotPublishRetiredPixels() = runBlocking {
        dao.create(base,first)
        app.store.save(base.id,scene(Color.GREEN))
        val full = docs.resolve("race.zip")
        archive.export(full)
        app.store.save(base.id,scene(Color.RED))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var count = 0
        val dir = app.cacheDir.resolve("race")
        lateinit var files: PageFiles
        val cache = ShelfCovers({ dir }) {
            val row = files.firstSheet(it)!!
            if (++count==1) { entered.complete(Unit); release.await() }
            com.inkslate.pdf.thumbnail(row.page.planned(),row.scene,null)
        }
        files = PageFiles(AtomicPageFileStore(app.filesDir),dao,cache::invalidate)
        val reader = async { withTimeout(10_000) { cache.images(base.id).filterNotNull().first() } }
        withTimeout(10_000) { entered.await() }
        try {
            val transfer = LibraryBackup(app.filesDir,app.library,files,::extractArchivePdf)
            full.inputStream().use { assertEquals(BackupType.FULL_LIBRARY,transfer.restore(it,true)) }
            assertTrue(dir.list()!!.isEmpty())
        } finally { release.complete(Unit) }
        assertEquals(Color.GREEN,ink(reader.await()))
        assertEquals(2,count)
        assertEquals(Color.GREEN,ink(BitmapFactory.decodeFile(dir.resolve("same.png").path)))
    }

    @Test fun offlineCacheDoesNotPreventSavingAndRetriesFailedInvalidationOnNextProcess() = runBlocking {
        dao.create(base,first)
        app.store.save(base.id,scene(Color.RED))
        assertEquals(Color.RED,ink(image(base.id)))
        val parked = app.cacheDir.resolve("offline-fixture")
        assertTrue(disk.renameTo(parked))
        disk.writeText("temporary obstruction")
        try {
            withContext(Dispatchers.IO) { app.store.save(base.id,scene(Color.BLUE)) }
            assertEquals(scene(Color.BLUE),app.store.firstSheet(base.id)?.scene)
            assertEquals("temporary obstruction",disk.readText())
        } finally {
            assertTrue(disk.delete())
            assertTrue(parked.renameTo(disk))
        }
        val prefs = app.getSharedPreferences("cover-recovery",0)
        assertEquals(setOf(base.id),prefs.getStringSet("retire",null))
        val restarted = ShelfCovers({ disk },recovery={ prefs }) { id ->
            val sheet = app.store.firstSheet(id)!!
            com.inkslate.pdf.thumbnail(sheet.page.planned(),sheet.scene,null)
        }
        val fresh = withTimeout(8_000) { restarted.images(base.id).filterNotNull().first() }
        assertEquals(Color.BLUE,ink(fresh))
        assertFalse(prefs.contains("retire"))
        assertEquals(Color.BLUE,ink(BitmapFactory.decodeFile(disk.resolve("same.png").path)))
    }
}
