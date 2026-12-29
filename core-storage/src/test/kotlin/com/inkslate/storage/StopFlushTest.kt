package com.inkslate.storage

import com.inkslate.canvas.PageScene
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.*
import kotlinx.coroutines.*
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class StopFlushTest {
    @get:Rule val temp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val page = PageScene("a",600f,900f)
    private val main get() = File(temp.root,"documents/doc/pages/a.bin")
    @AfterTest fun stop() { scope.cancel() }

    @Test fun stopWaitsForActualFileWriteWithoutDoingItOnCaller() {
        val store = AtomicPageFileStore(temp.root)
        val caller = Thread.currentThread()
        val ioThread = AtomicReference<Thread>()
        val writer = PageWriter(scope,{ doc,p ->
            ioThread.set(Thread.currentThread())
            store.write(doc,p)
        },{ throw it })
        writer.dirty("doc",page)
        assertEquals(FlushResult.SAVED,writer.flushBlocking())
        assertNotSame(caller,ioThread.get())
        assertEquals(PageRead(page,LoadStatus.OK),store.read("doc","a"))
        assertFalse(File("$main.tmp").exists())
    }

    @Test fun boundedWaitLeavesQueuedRevisionAliveBehindInFlightSave() {
        val store = AtomicPageFileStore(temp.root)
        val first = CountDownLatch(1)
        val release = CompletableDeferred<Unit>()
        val second = CountDownLatch(1)
        val latest = page.copy(width=800f)
        val writer = PageWriter(scope,{ doc,p ->
            if (p == page) {
                first.countDown()
                release.await()
            }
            store.write(doc,p)
            if (p == latest) second.countDown()
        },{ throw it })
        writer.dirty("doc",page)
        writer.flush()
        assertTrue(first.await(3,TimeUnit.SECONDS))
        writer.dirty("doc",latest)
        val start = System.nanoTime()
        val status = writer.flushBlocking(40)
        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start)
        assertEquals(FlushResult.TIMED_OUT,status)
        assertFalse(status.canNavigate)
        assertTrue(elapsed in 25..1000,"waited $elapsed ms")
        assertFalse(main.exists())
        release.complete(Unit)
        assertTrue(second.await(3,TimeUnit.SECONDS))
        assertEquals(latest,store.read("doc","a").scene)
        assertEquals(page,com.inkslate.canvas.PageCodec.decode(File("$main.bak").readBytes()))
    }

    @Test fun interruptedCallerDoesNotCancelIO() {
        val release = CompletableDeferred<Unit>()
        val started = CountDownLatch(1)
        val done = CountDownLatch(1)
        val writer = PageWriter(scope,{ _,_ ->
            started.countDown()
            release.await()
            done.countDown()
        },{ throw it })
        writer.dirty("doc",page)
        val result = AtomicReference<FlushResult>()
        val waiting = thread(isDaemon=true) { result.set(writer.flushBlocking(5000)) }
        assertTrue(started.await(3,TimeUnit.SECONDS))
        waiting.interrupt()
        waiting.join(1000)
        assertEquals(FlushResult.CANCELLED,result.get())
        release.complete(Unit)
        assertTrue(done.await(3,TimeUnit.SECONDS))
    }

    @Test fun failedWritesStayPendingAndReportTheOriginalProblem() {
        var fail = true
        val problem = IOException("disk full")
        val error = AtomicReference<Throwable>()
        val writer = PageWriter(scope,{ _,_ -> if (fail) throw problem },error::set)
        writer.dirty("doc",page)
        assertEquals(FlushResult.FAILED,writer.flushBlocking())
        assertSame(problem,error.get())
        fail = false
        assertEquals(FlushResult.SAVED,writer.flushBlocking())
    }

    @Test fun damageProtectsOriginalAndAllowsNavigationOnlyWithVerifiedCopy() {
        val store = AtomicPageFileStore(temp.root)
        store.write("doc",page)
        main.writeText("corrupt primary")
        File("$main.bak").writeText("corrupt backup")
        val error = AtomicReference<Throwable>()
        val writer = PageWriter(scope,store::write,error::set)
        val rev = page.copy(height=901f)
        writer.dirty("doc",rev)
        val result = runBlocking { writer.flushForNavigation().await() }
        assertEquals(FlushResult.DAMAGED_WITH_COPY,result)
        assertTrue(result.canNavigate)
        assertIs<DamagedPageException>(error.get())
        assertEquals("corrupt primary",main.readText())
        assertEquals("corrupt backup",File("$main.bak").readText())
        assertEquals(PageRead(rev,LoadStatus.RESCUED),store.read("doc","a"))
        writer.dirty("doc",page)
        assertEquals(FlushResult.DAMAGED_WITH_COPY,writer.flushBlocking())
        assertEquals(PageRead(page,LoadStatus.RESCUED),store.read("doc","a"))
        File("$main.recovery.bin").writeText("interrupted")
        assertEquals(PageRead(rev,LoadStatus.RESCUED),store.read("doc","a"))
        store.deletePage("doc","a")
        assertEquals(LoadStatus.MISSING,store.read("doc","a").status)
    }

    @Test fun unrelatedFailureCannotBeMaskedByDamagedPage() {
        val store = AtomicPageFileStore(temp.root)
        store.write("doc",page)
        main.writeText("corrupt")
        var fail = true
        val issue = AtomicReference<Throwable>()
        val writer = PageWriter(scope,{ doc,p ->
            if (p.pageId == "b" && fail) throw IOException("healthy page write failed")
            store.write(doc,p)
        },issue::set)
        val healthy = page.copy(pageId="b")
        writer.dirty("doc",healthy)
        writer.dirty("doc",page)
        val result = runBlocking { writer.flushForNavigation().await() }
        assertEquals(FlushResult.FAILED,result)
        assertFalse(result.canNavigate)
        assertEquals("healthy page write failed",issue.get().message)
        assertEquals(page,store.read("doc","a").scene)
        fail = false
        assertEquals(FlushResult.SAVED,writer.flushBlocking())
        assertEquals(healthy,store.read("doc","b").scene)
    }

    @Test fun cancellingNavigationWaiterDoesNotCancelInFlightWrite() {
        val store = AtomicPageFileStore(temp.root)
        val entered = CountDownLatch(1)
        val release = CompletableDeferred<Unit>()
        val done = CountDownLatch(1)
        val writer = PageWriter(scope,{ doc,p ->
            entered.countDown()
            release.await()
            store.write(doc,p)
            done.countDown()
        },{ throw it })
        writer.dirty("doc",page)
        val waiter = writer.flushForNavigation()
        assertTrue(entered.await(3,TimeUnit.SECONDS))
        waiter.cancel()
        release.complete(Unit)
        assertTrue(waiter.isCancelled)
        assertTrue(done.await(3,TimeUnit.SECONDS))
        assertEquals(page,store.read("doc","a").scene)
    }

    @Test fun failureAfterTimeoutIsReportedAndCanBeRetried() {
        val store = AtomicPageFileStore(temp.root)
        val release = CompletableDeferred<Unit>()
        val error = AtomicReference<Throwable>()
        val visible = CountDownLatch(1)
        var fail = true
        val writer = PageWriter(scope,{ doc,p ->
            release.await()
            if (fail) throw IOException("late failure")
            store.write(doc,p)
        },{ error.set(it); visible.countDown() })
        writer.dirty("doc",page)
        assertEquals(FlushResult.TIMED_OUT,writer.flushBlocking(10))
        release.complete(Unit)
        assertTrue(visible.await(3,TimeUnit.SECONDS))
        assertEquals("late failure",error.get().message)
        assertFalse(main.exists())
        fail = false
        assertEquals(FlushResult.SAVED,writer.flushBlocking())
        assertEquals(page,store.read("doc","a").scene)
    }

    @Test fun failedRescueDoesNotPromiseNavigationOrLoseAnEarlierCopy() {
        var fail = false
        val store = AtomicPageFileStore(temp.root) { from,to ->
            if (fail && to.fileName.toString().endsWith(".recovery.bin")) throw IOException("disk full")
            Files.move(from,to,StandardCopyOption.REPLACE_EXISTING)
        }
        val error = AtomicReference<Throwable>()
        val writer = PageWriter(scope,store::write,error::set)
        store.write("doc",page)
        main.writeText("broken")
        writer.dirty("doc",page)
        assertEquals(FlushResult.DAMAGED_WITH_COPY,writer.flushBlocking())
        val newest = page.copy(height=950f)
        writer.dirty("doc",newest)
        fail = true
        val status = writer.flushBlocking()
        assertEquals(FlushResult.FAILED,status)
        assertFalse(status.canNavigate)
        assertEquals("disk full",error.get().message)
        assertEquals(PageRead(page,LoadStatus.RESCUED),store.read("doc","a"))
        assertEquals("broken",main.readText())
        fail = false
        assertEquals(FlushResult.DAMAGED_WITH_COPY,writer.flushBlocking())
        assertEquals(PageRead(newest,LoadStatus.RESCUED),store.read("doc","a"))
    }

    @Test fun stoppedScopeIsNotReportedAsSaved() {
        val writer = PageWriter(scope,{ _,_ -> fail("should not run") },{})
        scope.cancel()
        writer.dirty("doc",page)
        assertEquals(FlushResult.CANCELLED,writer.flushBlocking())
    }
}
