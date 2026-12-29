package com.inkslate.pdf

import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SourceMoveTest {
    @get:Rule val dir = TemporaryFolder()
    private val content = ByteArray(8201) { it.toByte() }

    @Test fun unsupportedAtomicMovesPublishOnlyTheFinishedCopy() {
        for (error in listOf(AtomicMoveNotSupportedException("tmp", "target", "unavailable"),
            UnsupportedOperationException("ATOMIC_MOVE"))) {
            val folder = dir.newFolder().toPath()
            val tmp = Files.write(folder.resolve("source.pdf.tmp"), content)
            val source = folder.resolve("source.pdf")
            var attempts = 0
            publishSource(tmp, source) { from, to ->
                attempts++
                assertArrayEquals(content, Files.readAllBytes(from))
                assertFalse(Files.exists(to))
                throw error
            }
            assertEquals(1, attempts)
            assertFalse(Files.exists(tmp))
            assertArrayEquals(content, Files.readAllBytes(source))
        }
    }

    @Test fun lateCollisionDoesNotOverwriteOrDiscardEitherFile() {
        val folder = dir.root.toPath()
        val tmp = Files.write(folder.resolve("source.pdf.tmp"), content)
        val source = folder.resolve("source.pdf")
        assertThrows(FileAlreadyExistsException::class.java) {
            publishSource(tmp, source) { _, to ->
                Files.write(to, byteArrayOf(5, 6))
                throw UnsupportedOperationException()
            }
        }
        assertArrayEquals(byteArrayOf(5, 6), Files.readAllBytes(source))
        assertArrayEquals(content, Files.readAllBytes(tmp))
    }

    @Test fun unrelatedMoveFailureDoesNotTryToPublish() {
        val folder = dir.root.toPath()
        val tmp = Files.write(folder.resolve("source.pdf.tmp"), content)
        val source = folder.resolve("source.pdf")
        val error = IOException("storage full")
        assertSame(error, assertThrows(IOException::class.java) {
            publishSource(tmp, source) { _, _ -> throw error }
        })
        assertFalse(Files.exists(source))
        assertArrayEquals(content, Files.readAllBytes(tmp))
    }

    @Test fun rollbackDoesNotRemoveAnUnexpectedDestinationInTheNewDirectory() = runBlocking {
        val folder = dir.root.resolve("new")
        val source = folder.resolve("source.pdf")
        val failure = runCatching {
            SourcePdf.import(folder, {
                source.writeText("existing asset")
                content.inputStream()
            }, {}, { _, _ -> fail() }) { fail() }
        }.exceptionOrNull()
        assertEquals(PdfFailure.IO, (failure as PdfException).failure)
        assertTrue(failure.cause is FileAlreadyExistsException)
        assertEquals("existing asset", source.readText())
        assertFalse(folder.resolve("source.pdf.tmp").exists())
    }

    @Test fun interruptedInputNeverPublishesThePartialCopy() = runBlocking {
        val folder = dir.root.resolve("new")
        val input = object : ByteArrayInputStream(content) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (pos > 0) throw IOException("input disconnected")
                return super.read(buffer, offset, 500)
            }
        }
        val failure = runCatching {
            SourcePdf.import(folder, { input }, {}, { _, _ -> fail() }) { fail() }
        }.exceptionOrNull()
        assertEquals(PdfFailure.IO, (failure as PdfException).failure)
        assertEquals("input disconnected", failure.cause?.message)
        assertFalse(folder.exists())
    }
}
