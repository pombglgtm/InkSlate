package com.inkslate.storage

import com.inkslate.canvas.PageScene
import com.inkslate.canvas.PageCodec
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.*
import java.util.zip.CRC32
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.test.*
import org.junit.Rule
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class RecoveryTest {
    @get:Rule val temp = TemporaryFolder()
    private val a = PageScene("a",600f,700f)
    private val b = a.copy(width=650f)
    private val main get() = File(temp.root,"documents/doc/pages/a.bin")

    @Test fun unsupportedAtomicMoveUsesValidatedBackupAtEveryGeneration() {
        val store = AtomicPageFileStore(temp.root) { from,to ->
            throw AtomicMoveNotSupportedException(from.toString(),to.toString(),"test")
        }
        store.write("doc",a)
        assertEquals(a,PageCodec.decode(File("$main.bak").readBytes()))
        store.write("doc",b)
        assertEquals(b,store.read("doc","a").scene)
        main.writeText("interrupted")
        assertEquals(PageRead(a,LoadStatus.RECOVERED),store.read("doc","a"))
        store.write("doc",b)
        assertEquals(a,PageCodec.decode(File("$main.bak").readBytes()))
        assertEquals(b,store.read("doc","a").scene)
    }

    @Test fun failureBetweenBackupAndReplacementPreservesBothValidGenerations() {
        val store = AtomicPageFileStore(temp.root)
        store.write("doc",a)
        val fail = AtomicPageFileStore(temp.root) { from,to ->
            if (to.fileName.toString().endsWith(".bin")) throw IOException("interrupted")
            Files.move(from,to,StandardCopyOption.REPLACE_EXISTING)
        }
        assertFailsWith<IOException> { fail.write("doc",b) }
        assertEquals(PageRead(a,LoadStatus.OK),store.read("doc","a"))
        assertEquals(a,PageCodec.decode(File("$main.bak").readBytes()))
        assertEquals(b,PageCodec.decode(File("$main.tmp").readBytes()))
        store.write("doc",b)
        assertEquals(PageRead(b,LoadStatus.OK),store.read("doc","a"))
    }

    @Test fun malformedCborWithCorrectChecksumFallsBack() {
        val store = AtomicPageFileStore(temp.root)
        store.write("doc",a)
        store.write("doc",b)
        val bytes = main.readBytes()
        bytes[16] = 0xff.toByte()
        val crc = CRC32().apply { update(bytes,16,bytes.size-16) }.value.toInt()
        ByteBuffer.wrap(bytes).putInt(12,crc)
        main.writeBytes(bytes)
        assertEquals(PageRead(a,LoadStatus.RECOVERED),store.read("doc","a"))
    }

    @Test fun deletedPageCannotBeRecreatedByLateSave() = runTest {
        val gate = CompletableDeferred<Unit>()
        var member = true
        val store = AtomicPageFileStore(temp.root)
        val files = PageFiles(store) { _,_ -> gate.await(); member }
        val writing = launch { files.save("doc",a) }
        runCurrent()
        val deleting = launch { files.deletePage("doc","a") { member=false } }
        runCurrent()
        gate.complete(Unit)
        joinAll(writing,deleting)
        files.save("doc",b)
        assertEquals(LoadStatus.MISSING,store.read("doc","a").status)
        assertFalse(main.exists())
        assertFails { files.read("doc","a") }
    }

    @Test fun failedPageDoesNotBlockAnotherNotebook() = runTest {
        var bad = true
        val saved = mutableListOf<String>()
        val writer = PageWriter(this,{ doc,_ ->
            if (doc == "a" && bad) throw IOException("write")
            saved.add(doc)
        },{})
        writer.dirty("a",a)
        writer.dirty("b",b)
        assertFalse(writer.flush().await())
        assertEquals(listOf("b"),saved)
        bad = false
        assertTrue(writer.flush().await())
        assertEquals(listOf("b","a"),saved)
    }

    @Test fun sustainedWritingCheckpointsBeforeIdle() = runTest {
        val widths = mutableListOf<Float>()
        val writer = PageWriter(this,{ _,p -> widths.add(p.width) },{ throw it })
        repeat(12) { i ->
            writer.dirty("doc",a.copy(width=600f+i))
            advanceTimeBy(200)
            runCurrent()
        }
        assertEquals(listOf(609f),widths)
        advanceUntilIdle()
        assertEquals(listOf(609f,611f),widths)
    }
}
