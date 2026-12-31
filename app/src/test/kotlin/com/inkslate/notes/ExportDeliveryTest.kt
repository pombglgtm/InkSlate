package com.inkslate.notes

import com.inkslate.pdf.DocumentPagePlan
import com.inkslate.pdf.PlannedPage
import java.io.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ExportDeliveryTest {
    @get:Rule val dir = TemporaryFolder()
    private val warning = "目标位置可能残留空文件或残缺文件，请手动清理"
    private val request = ExportRequest(Output.PAGE, "book", "page")

    @Test fun onlyTheExplicitPendingTapeRequestSurvivesRecreationAndNeverLeaksToTheNextResult() {
        val picker = ExportPicker()
        val keep = request.copy(keepTape=true)
        assertTrue(picker.begin(keep))
        assertFalse(picker.begin(request))
        val bytes = ByteArrayOutputStream().also { buffer -> ObjectOutputStream(buffer).use { it.writeObject(picker) } }
        val restored = ObjectInputStream(bytes.toByteArray().inputStream()).use { it.readObject() as ExportPicker }
        val accepted = mutableListOf<ExportRequest>()
        restored.receive("only") { r,_ -> accepted.add(r) }
        restored.receive("stale") { r,_ -> accepted.add(r) }
        assertTrue(restored.begin(keep))
        restored.receive<String>(null) { _,_ -> fail() }
        assertTrue(restored.begin(request))
        restored.receive("next") { r,_ -> accepted.add(r) }
        assertEquals(listOf(keep,request),accepted)
    }

    private fun assertOriginal(expected: Throwable, actual: Throwable) {
        // Coroutine stack-trace recovery can copy an exception at the IO boundary.
        assertEquals(expected.javaClass, actual.javaClass)
        assertEquals(expected.message, actual.message)
        assertTrue(generateSequence(actual) { it.cause }.any { it === expected })
    }

    /** Inject only IO endpoints. Use the production job, validation, copy loop and failure messages. */
    private inner class Delivery {
        val events = mutableListOf<String>()
        val stage = File(dir.root, "stage-" + System.nanoTime())
        val results = mutableListOf<ExportFailure?>()
        val bytes = ByteArray(65539) { it.toByte() }
        var busy = false
        var current: String? = request.documentId
        var save: suspend () -> Boolean = { true }
        var create: () -> File = { stage.apply { createNewFile() } }
        var generate: suspend (File) -> Unit = { it.writeBytes(bytes) }
        var write: () -> Unit = {}
        var flush: () -> Unit = {}
        var close: () -> Unit = {}
        var remove: () -> Boolean = { true }
        var protectedTarget: () -> Boolean = { stream.size() > 0 }
        val stream = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) {
                events.add("write")
                super.write(b, off, len)
                this@Delivery.write.invoke()
            }
            override fun flush() {
                events.add("flush")
                this@Delivery.flush.invoke()
            }
            override fun close() {
                events.add("close")
                assertTrue(stage.exists())
                this@Delivery.close.invoke()
            }
        }
        var open: () -> OutputStream? = { stream }

        fun start(scope: CoroutineScope): Job {
            val caller = Thread.currentThread()
            val target = CreatedDocument(
                newStage = { assertNotSame(caller, Thread.currentThread()); events.add("stage"); create() },
                open = { events.add("open"); open() },
                delete = {
                    assertNotSame(caller, Thread.currentThread())
                    assertFalse("private stage must go before external cleanup", stage.exists())
                    events.add("delete")
                    remove()
                },
                protectedTarget = { assertNotSame(caller, Thread.currentThread()); protectedTarget() }
            )
            return scope.launchExport(target, prepare = {
                events.add("prepare")
                request.validate(busy, current) { events.add("save"); save() }
                generate
            }) {
                assertSame(caller, Thread.currentThread())
                events.add("finish")
                results.add(it)
            }
        }

        fun failed(deleted: Boolean = true): ExportFailure {
            assertFalse(stage.exists())
            assertEquals(1, events.count { it == "delete" })
            assertEquals(listOf("delete", "finish"), events.takeLast(2))
            if ("write" in events) assertEquals("close", events[events.lastIndex - 2])
            val failure = requireNotNull(results.single())
            assertEquals(if (deleted) Cleanup.DELETED else Cleanup.UNCONFIRMED, failure.cleanup)
            assertEquals(!deleted, failure.message.contains(warning))
            return failure
        }
    }

    @Test fun pickerConsumesOnlyOneCreatedTargetAndIgnoresNullAndReplays() {
        val picker = ExportPicker()
        val calls = mutableListOf<Pair<ExportRequest, String>>()
        val accept = { r: ExportRequest, target: String -> calls.add(r to target); Unit }
        picker.receive("not-created", accept)
        assertTrue(picker.begin(request))
        picker.receive(null, accept)
        assertTrue(calls.isEmpty())
        assertTrue(picker.begin(request))
        assertFalse(picker.begin(request.copy(documentId = "other")))
        val state = ByteArrayOutputStream()
        ObjectOutputStream(state).use { it.writeObject(picker) }
        val restored = ObjectInputStream(state.toByteArray().inputStream()).use { it.readObject() as ExportPicker }
        restored.receive("created", accept)
        restored.receive("created", accept)
        assertEquals(listOf(request to "created"), calls)
    }

    @Test fun successFlushesAndClosesBeforeReportingWithoutDeleting() = runBlocking {
        val d = Delivery()
        d.start(this).join()
        assertEquals(listOf("prepare", "save", "stage", "open", "write", "write", "flush", "close", "finish"), d.events)
        assertArrayEquals(d.bytes, d.stream.toByteArray())
        assertNull(d.results.single())
        assertFalse(d.stage.exists())
    }

    @Test fun unexpectedExistingContentIsNeitherOpenedNorDeletedEvenOnRejection() = runBlocking {
        for (occupied in listOf(false, true)) {
            val d = Delivery().apply { busy = occupied; protectedTarget = { true } }
            d.start(this).join()
            val failure = requireNotNull(d.results.single())
            assertEquals(Cleanup.PROTECTED, failure.cleanup)
            assertTrue(failure.message.contains("已保留原文件"))
            assertFalse("open" in d.events)
            assertFalse("delete" in d.events)
            assertFalse(d.stage.exists())
        }
    }

    @Test fun busyStaleDocumentAndSaveRejectionCleanOnlyNewDestination() = runBlocking {
        for ((busy, current, reason) in listOf(
            Triple(true, "book", "另一项操作正在进行"),
            Triple(false, "other", "文档已切换"),
            Triple(false, null, "文档已切换"),
            Triple(false, "book", "保存未完成")
        )) {
            val d = Delivery()
            d.busy = busy
            d.current = current
            d.save = { false }
            d.start(this).join()
            assertTrue(d.failed().message.contains(reason))
            assertEquals(reason == "保存未完成", "save" in d.events)
            assertFalse("stage" in d.events)
        }
    }

    @Test fun rejectionCannotCancelOrCleanAnotherTransfer() = runBlocking {
        val waiting = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val first = Delivery().apply {
            generate = { waiting.complete(Unit); resume.await(); it.writeBytes(bytes) }
        }
        val running = first.start(this)
        try {
            withTimeout(5000) { waiting.await() }
            val second = Delivery().apply { busy = true; remove = { false } }
            second.start(this).join()
            assertTrue(second.failed(false).message.contains("另一项操作"))
            assertTrue(running.isActive)
            assertTrue(first.stage.exists())
        } finally { resume.complete(Unit) }
        running.join()
        assertNull(first.results.single())
        assertArrayEquals(first.bytes, first.stream.toByteArray())
        assertFalse("delete" in first.events)
    }

    @Test fun alreadyCancelledParentStillDeletesWithoutEnteringPreparation() = runBlocking {
        val d = Delivery()
        val parent = Job().also { it.cancel() }
        val job = d.start(CoroutineScope(coroutineContext + parent))
        job.join()
        assertTrue(job.isCancelled)
        assertEquals("已取消导出", d.failed().message)
        assertEquals(listOf("delete", "finish"), d.events)
    }

    @Test fun cancellationWhileWaitingForSaveDoesNotLoseFailedCleanupNotice() = runBlocking {
        val d = Delivery()
        d.save = { awaitCancellation() }
        d.remove = { throw SecurityException("revoked") }
        val job = d.start(this)
        job.cancelAndJoin()
        assertEquals("已取消导出。$warning", d.failed(false).message)
        assertFalse("stage" in d.events)
    }

    @Test fun stageCreationFailureAndEmptyGenerationNeverOpenDestination() = runBlocking {
        val failure = IOException("cache full")
        val noStage = Delivery().apply { create = { throw failure } }
        noStage.start(this).join()
        assertOriginal(failure, noStage.failed().cause)
        assertFalse("open" in noStage.events)
        val empty = Delivery().apply { generate = {} }
        empty.start(this).join()
        assertTrue(empty.failed().message.contains("没有生成"))
        assertFalse("open" in empty.events)
    }

    @Test fun productionPngSizeRejectionCleansTargetBeforeAnyWrite() = runBlocking {
        val plan = DocumentPagePlan(List(1000) { PlannedPage("p$it", null, 600f, 800f) })
        val d = Delivery().apply {
            generate = { stage ->
                generateExport(stage, Output.STRIP, null, plan, { error("should not read scenes") }) {}
            }
        }
        d.start(this).join()
        val failure = d.failed()
        assertTrue(failure.cause is IllegalArgumentException)
        assertEquals("导出失败 · 长图过大，请分批导出或选择当前页", failure.message)
        assertFalse("open" in d.events)
    }

    @Test fun damagedPageAndMemoryErrorsKeepOriginalFailure() = runBlocking {
        for (cause in listOf(IllegalStateException("页面损坏"), OutOfMemoryError("bitmap"),
            StackOverflowError("malformed"))) {
            val d = Delivery().apply { generate = { it.writeText("partial"); throw cause } }
            d.start(this).join()
            val result = d.failed()
            assertOriginal(cause, result.cause)
            assertTrue(result.message.startsWith("导出失败"))
            assertFalse("open" in d.events)
        }
    }

    @Test fun cancellationDuringGenerationRemovesPrivateAndExternalFiles() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val d = Delivery().apply {
            generate = { it.writeText("partial"); entered.complete(Unit); awaitCancellation() }
        }
        val job = d.start(this)
        withTimeout(5000) { entered.await() }
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertEquals("已取消导出", d.failed().message)
        assertFalse("open" in d.events)
    }

    @Test fun nullStreamAndOpeningExceptionAreBothFailures() = runBlocking {
        val denied = SecurityException("write denied")
        val noStream = Delivery().apply { open = { null } }
        noStream.start(this).join()
        assertTrue(noStream.failed().message.contains("无法打开"))
        val d = Delivery().apply { open = { throw denied } }
        d.start(this).join()
        assertOriginal(denied, d.failed().cause)
        assertFalse("close" in d.events)
    }

    @Test fun partialWriteAndFailedCloseRetainOriginalErrorBeforeDelete() = runBlocking {
        val original = IOException("write interrupted")
        val closing = IOException("close failed")
        val d = Delivery().apply {
            write = { throw original }
            close = { throw closing }
            remove = { throw IOException("provider unavailable") }
        }
        d.start(this).join()
        assertEquals(65536, d.stream.size())
        val failure = d.failed(false)
        assertOriginal(original, failure.cause)
        assertSame(closing, original.suppressed.single())
        assertEquals("导出失败 · write interrupted。$warning", failure.message)
        assertFalse("flush" in d.events)
    }

    @Test fun flushAndCloseFailuresAreNeverCommitted() = runBlocking {
        for (step in listOf("flush", "close")) {
            val error = IOException(step)
            val d = Delivery()
            if (step == "flush") d.flush = { throw error } else d.close = { throw error }
            d.remove = { false }
            d.start(this).join()
            assertOriginal(error, d.failed(false).cause)
            assertEquals(listOf("flush", "close", "delete", "finish"), d.events.takeLast(4))
        }
    }

    @Test fun cancellationDuringFirstWriteClosesThenDeletesAndRethrows() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val d = Delivery().apply {
            write = { entered.complete(Unit); check(release.await(5, TimeUnit.SECONDS)) }
            remove = { false }
        }
        val job = d.start(this)
        withTimeout(5000) { entered.await() }
        job.cancel()
        release.countDown()
        job.join()
        assertTrue(job.isCancelled)
        assertEquals("已取消导出。$warning", d.failed(false).message)
        assertEquals(65536, d.stream.size())
        assertFalse("flush" in d.events)
    }

    @Test fun lateCancellationAfterNormalCloseCannotUndoCommit() = runBlocking {
        val parent = Job()
        val d = Delivery().apply { close = { parent.cancel() } }
        val job = d.start(CoroutineScope(coroutineContext + parent))
        job.join()
        assertTrue(job.isCancelled)
        assertArrayEquals(d.bytes, d.stream.toByteArray())
        assertEquals(listOf("flush", "close", "finish"), d.events.takeLast(3))
        assertNull(d.results.single())
        assertFalse("delete" in d.events)
        assertFalse(d.stage.exists())
    }

    @Test fun cancellationDuringDeletionCannotMaskWriteErrorOrDropWarning() = runBlocking {
        val original = IOException("no space")
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val d = Delivery().apply {
            write = { throw original }
            remove = {
                entered.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS))
                throw SecurityException("delete denied")
            }
        }
        val job = d.start(this)
        withTimeout(5000) { entered.await() }
        job.cancel()
        release.countDown()
        job.join()
        assertTrue(job.isCancelled)
        val failure = d.failed(false)
        assertOriginal(original, failure.cause)
        assertEquals("导出失败 · no space。$warning", failure.message)
    }
}
