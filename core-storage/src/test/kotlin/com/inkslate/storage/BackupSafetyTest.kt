package com.inkslate.storage

import android.content.Context
import androidx.room.Room
import com.inkslate.canvas.*
import java.io.*
import java.nio.file.Files
import java.util.zip.*
import kotlinx.coroutines.*
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class BackupSafetyTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val root = Files.createTempDirectory("isolated-restore").toFile()
    private fun open() = Room.databaseBuilder(context,Library::class.java,"isolated.db").withLibraryMigrations().allowMainThreadQueries().build()
    private var db = open()
    private val dao get() = db.dao()
    private val files = PageFiles(AtomicPageFileStore(root),dao)
    private fun archive(limits: ArchiveLimits=ArchiveLimits(),hook: (String)->Unit={}) =
        LibraryBackup(root,db,files,{ _,_,_ -> error("no PDF in fixture") },limits,hook)
    private var document = DocumentEntity("d",null,"import","A4",600f,800f,"BLANK")
    private val page = PageEntity("p","d",0,600f,800f,"BLANK")
    private lateinit var original: DocumentEntity
    private val bin = root.resolve("documents/d/pages/p.bin")
    private fun scene(value: String) = PageScene("p",600f,800f,listOf(TextElement("t",Bounds(5f,6f,80f,60f),1,0,value)))
    private val zip = root.resolve("fixture.zip")
    private lateinit var bytes: ByteArray

    @Before fun setup() = runBlocking {
        dao.create(document,page)
        files.save("d",scene("import"))
        document = checkNotNull(dao.document("d"))
        assertTrue(document.createdAt > 0 && document.updatedAt > document.createdAt)
        archive().export(zip)
        dao.renameDocument("d","protected")
        files.save("d",scene("protected"))
        original = checkNotNull(dao.document("d"))
        assertTrue(original.updatedAt > document.updatedAt)
        assertEquals(document.copy(title="protected",updatedAt=original.updatedAt),original)
        bytes = bin.readBytes()
    }
    @After fun close() { db.close(); root.deleteRecursively() }

    private fun entries() = ZipFile(zip).use { z ->
        z.entries().asSequence().associate { it.name to z.getInputStream(it).readBytes() }.toMutableMap()
    }
    private fun build(entries: Map<String,ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { stream ->
            for ((key,value) in entries) {
                stream.putNextEntry(ZipEntry(key))
                stream.write(value)
                stream.closeEntry()
            }
        }
        return out.toByteArray()
    }
    private suspend fun intact() {
        assertEquals(listOf(original),dao.allDocs())
        assertArrayEquals(bytes,bin.readBytes())
        assertEquals(setOf(null,"p"),dao.global("protected").map { it.pageId }.toSet())
        assertTrue(dao.global("import").isEmpty())
        assertTrue(root.list()!!.none { it.startsWith("import-") || it.startsWith("restore-") || it=="restore.journal" })
    }
    private suspend fun reject(data: ByteArray,backup: LibraryBackup=archive(),full: Boolean=true) {
        val result = runCatching { backup.restore(data.inputStream(),full) }
        assertTrue("unexpected successful import",result.isFailure)
        intact()
    }

    @Test fun legacySparseM1OrdinalsArePreservedAndHitsUseLogicalPageNumbers() = runBlocking {
        val sparse = page.copy(id="legacy",pageIndex=5)
        dao.insertPage(sparse)
        files.save("d",scene("legacy text").copy(pageId=sparse.id))
        archive().export(zip)
        zip.inputStream().use { archive().restore(it,true) }
        assertEquals(listOf(page,sparse),dao.pages("d"))
        assertEquals(1,dao.global("legacy text").single().pageIndex)
    }

    @Test fun traversalDriveAndAbsoluteNamesNeverCreateOutsideFiles() = runBlocking {
        for (name in listOf("../escape","/escape","\\escape","C:/escape","documents/../escape",
            "documents/d/assets/../../escape","documents/d/pages/..\\escape.bin")) {
            reject(build(entries().apply { put(name,byteArrayOf(7)) }))
        }
        assertFalse(root.resolve("escape").exists())
    }

    @Test fun truncateGarbageDuplicateDigestMissingAndExtraEntriesAreRejected() = runBlocking {
        val input = zip.readBytes()
        reject(input.copyOf(input.size-10))
        reject(input.copyOf(input.size/2))
        reject("not zip".encodeToByteArray())
        reject(input,full=false)
        val path = "documents/d/pages/p.bin"
        reject(build(entries().apply { remove(path) }))
        reject(build(entries().apply { remove("manifest.json") }))
        reject(build(entries().apply { put(path,PageCodec.encode(scene("forged"))) }))
        reject(build(entries().apply { put("documents/d/pages/x.bin",getValue(path)) }))
        val duplicate = build(entries().apply { put("documents/d/pages/z.bin",getValue(path)) })
        val name = "documents/d/pages/z.bin".encodeToByteArray()
        for (i in 0..duplicate.size-name.size) if (duplicate[i] == name[0] &&
            name.indices.all { duplicate[i+it] == name[it] }) duplicate[i+18] = 'p'.code.toByte()
        reject(duplicate)
    }

    @Test fun invalidMetadataWithCorrectBinaryDigestsCannotDisplaceLibrary() = runBlocking {
        val payload = entries()
        val m = archiveJson.decodeFromString<BackupManifest>(payload.getValue("manifest.json").decodeToString())
        for (bad in listOf(m.copy(version=999),m.copy(documents=listOf(document.copy(id="../d"))),
            m.copy(pages=listOf(page,page)),m.copy(pages=listOf(page.copy(width=12f))),
            m.copy(pages=listOf(page.copy(pageIndex=-1))),m.copy(pages=listOf(page.copy(template="unknown"))),
            m.copy(folders=listOf(FolderEntity("a","a","loop"))),m.copy(documents=listOf(document.copy(folderId="lost"))),
            m.copy(document_tags=listOf(DocumentTagCrossRef("d","missing"))))) {
            payload["manifest.json"] = archiveJson.encodeToString(bad).encodeToByteArray()
            reject(build(payload))
        }
    }

    @Test fun streamedLimitsCountInflatedBytesEvenWithDescriptorAndSmallCompressedPayload() = runBlocking {
        val input = zip.readBytes()
        reject(input,archive(ArchiveLimits(entries=1)))
        reject(input,archive(ArchiveLimits(bytes=50)))
        reject(input,archive(ArchiveLimits(manifestBytes=20)))
        reject(input,archive(ArchiveLimits(inputBytes=40)))
        val bomb = build(mapOf("documents/d/assets/x.png" to ByteArray(1024*1024)))
        assertTrue(bomb.size < 4096)
        reject(bomb,archive(ArchiveLimits(bytes=4096)))
    }

    @Test fun ioFailureAtEachRenameAndCancellationRestoreExactOldBytes() = runBlocking {
        for (phase in listOf("validated","retired","swapped")) {
            reject(zip.readBytes(),archive { if (it == phase) throw IOException("simulated full disk") })
        }
        reject(zip.readBytes(),archive { if (it == "swapped") throw CancellationException("abort") })
        val job = launch(Dispatchers.IO) {
            zip.inputStream().use { archive().restore(it,true) { currentCoroutineContext().cancel() } }
        }
        job.join()
        assertTrue(job.isCancelled)
        intact()
    }

    private class PowerCut : Error()
    private suspend fun restart(phase: String) {
        val crash = runCatching { zip.inputStream().use { archive { if (it == phase) throw PowerCut() }.restore(it,true) } }
        assertTrue(crash.exceptionOrNull() is PowerCut)
        assertTrue(root.resolve("restore.journal").isFile)
        db.close()
        db = open()
        recoverLibrary(root,db)
        recoverLibrary(root,db)
    }

    @Test fun reopenedRoomRollsBackAfterOldDirectoryRetires() = runBlocking {
        restart("retired")
        intact()
    }

    @Test fun reopenedRoomRollsBackAfterSwapBeforeCommit() = runBlocking {
        restart("swapped")
        intact()
    }

    @Test fun reopenedRoomKeepsNewGenerationAfterCommitBeforeCleanup() = runBlocking {
        restart("committed")
        assertEquals(document,dao.document("d"))
        assertEquals(scene("import"),PageCodec.decode(bin.readBytes()))
        assertEquals(setOf(null,"p"),dao.global("import").map { it.pageId }.toSet())
        assertTrue(dao.global("protected").isEmpty())
    }

    @Test fun staleWritersAndPdfIndexingCannotCrossSwitchEvenIfIdsRecur() = runBlocking {
        val epoch = files.generation
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val backup = archive { if (it == "swapped") {
            started.complete(Unit)
            runBlocking { withTimeout(5000) { release.await() } }
        } }
        val change = async(Dispatchers.IO) { zip.inputStream().use { backup.restore(it,true) } }
        withTimeout(8000) { started.await() }
        val write = async(start=CoroutineStart.UNDISPATCHED) { runCatching { files.save(epoch,"d",scene("stale")) } }
        val index = async(start=CoroutineStart.UNDISPATCHED) { files.index(epoch,page.copy(sourcePdfPageIndex=0),"stale") }
        assertFalse(write.isCompleted || index.isCompleted)
        release.complete(Unit)
        change.await()
        assertTrue(write.await().isFailure)
        index.await()
        assertEquals(scene("import"),files.read("d","p").scene)
        assertTrue(dao.global("stale").isEmpty())
    }

    @Test fun committedCleanupFailureStillRetiresOldWriters() = runBlocking {
        val epoch = files.generation
        val result = runCatching {
            zip.inputStream().use { archive { if (it == "committed") throw IOException("cleanup") }.restore(it,true) }
        }
        assertTrue(result.isFailure)
        assertTrue(runCatching { files.save(epoch,"d",scene("stale")) }.isFailure)
        assertEquals(document,dao.document("d"))
        assertEquals(scene("import"),PageCodec.decode(bin.readBytes()))
    }
}
