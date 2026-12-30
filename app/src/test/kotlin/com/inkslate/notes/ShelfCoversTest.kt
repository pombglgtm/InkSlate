package com.inkslate.notes

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ShelfCoversTest {
    private val dir = RuntimeEnvironment.getApplication().cacheDir.resolve("shelf-test")
    private fun bitmap(color: Int = Color.BLUE) =
        Bitmap.createBitmap(64,64,Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
    private suspend fun ShelfCovers.image(id:String) = withTimeout(10_000) { images(id).filterNotNull().first() }
    private fun names() = dir.list().orEmpty().toSet()
    private fun file(id:String) = dir.resolve("$id.png")
    private fun color(bitmap: Bitmap?) = bitmap!!.getPixel(10,10)

    @Test fun oneOffMainThreadRendererCoalescesCollectorsAndUsesMemoryThenDisk() = runBlocking {
        val peak = AtomicInteger()
        val active = AtomicInteger()
        val calls = AtomicInteger()
        val cache = ShelfCovers({dir},memoryBytes=64*64*4) {
            assertNotSame(Looper.getMainLooper(),Looper.myLooper())
            val count = active.incrementAndGet()
            peak.updateAndGet { maxOf(it,count) }
            calls.incrementAndGet()
            delay(10)
            active.decrementAndGet()
            bitmap()
        }
        val first = (1..8).map { async { cache.image("a") } }.awaitAll()
        assertTrue(first.all { it === first.first() })
        assertEquals(1,calls.get())
        (1..8).map { async { cache.image("other$it") } }.awaitAll()
        assertEquals(1,peak.get())
        assertEquals(9,calls.get())
        assertFalse(first.first().isRecycled)
        val cold = cache.image("a")
        assertNotSame(first.first(),cold)
        assertEquals(Color.BLUE,color(cold))
        assertSame(cold,cache.image("a"))
        val reopened = ShelfCovers({dir}) { calls.incrementAndGet(); bitmap(Color.RED) }
        assertEquals(Color.BLUE,color(reopened.image("a")))
        assertEquals(9,calls.get())
        assertTrue(names().all { it.endsWith(".png") })
        println("SHELF_CONCURRENCY peak=${peak.get()} collectors=16 renders=${calls.get()}")
    }

    @Test fun diskLruHonorsByteCeilingTouchesHitsAndRecoversTruncatedAndAbandonedWrites() = runBlocking {
        val one = ByteArrayOutputStream().use {
            assertTrue(bitmap().compress(Bitmap.CompressFormat.PNG,100,it))
            it.size().toLong()
        }
        val calls = AtomicInteger()
        val cache = ShelfCovers({dir},diskBytes=2*one) { calls.incrementAndGet(); bitmap() }
        val temps = dir.apply { mkdirs() }.resolve("stale.tmp")
        temps.writeBytes(ByteArray(250))
        for (key in listOf("a","b","a","c")) {
            cache.image(key)
            assertTrue(dir.listFiles()!!.sumOf { it.length() } <= 2*one)
        }
        assertEquals(3,calls.get())
        assertEquals(setOf("a.png","c.png"),names())
        file("c").writeText("broken")
        val reopened = ShelfCovers({dir},diskBytes=2*one) { calls.incrementAndGet(); bitmap() }
        assertEquals(Color.BLUE,color(reopened.image("c")))
        assertEquals(4,calls.get())
        assertNotNull(BitmapFactory.decodeFile(file("c").path))
        val tiny = ShelfCovers({dir},diskBytes=one-1) { bitmap() }
        assertEquals(Color.BLUE,color(tiny.image("oversized")))
        assertTrue(names().isEmpty())
        assertTrue(runCatching { cache.image("../escape") }.isFailure)
        assertFalse(File(dir.parentFile,"escape.png").exists())
        println("SHELF_DISK one=$one quota=${2*one} lengths=${dir.listFiles()!!.map { it.length() }}")
    }

    @Test fun delayedRenderCannotRepopulateAfterPurgeOrSameIdRestore() = runBlocking {
        for (full in listOf(false,true)) withTimeout(10_000) {
            val entered = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val calls = AtomicInteger()
            val original = bitmap(Color.RED)
            val cache = ShelfCovers({dir}) { id ->
                if (id == "other") bitmap() else if (calls.incrementAndGet()==1) {
                    entered.complete(Unit)
                    finish.await()
                    original
                } else if (full) bitmap(Color.GREEN) else null
            }
            val other = cache.image("other")
            val colors = Channel<Int?>(Channel.UNLIMITED)
            val watching = launch {
                cache.images("d").collect { colors.send(it?.let(::color)) }
            }
            assertNull(colors.receive())
            entered.await()
            cache.invalidate(if (full) null else "d")
            if (full) assertTrue(names().isEmpty()) else assertSame(other,cache.cached("other"))
            finish.complete(Unit)
            assertNull(colors.receive())
            if (full) {
                assertEquals(Color.GREEN,colors.receive())
                assertEquals(Color.GREEN,color(BitmapFactory.decodeFile(file("d").path)))
            } else {
                while (calls.get()<2) yield()
                assertTrue(colors.tryReceive().isFailure)
                assertNull(cache.cached("d"))
                assertFalse(file("d").exists())
            }
            assertFalse(original.isRecycled)
            watching.cancelAndJoin()
            cache.invalidate(null)
            assertTrue(names().isEmpty())
        }
    }

    @Test fun alreadyDispatchedPixelsCannotReachAStalledUiAfterSameIdRestore() = runBlocking {
        withTimeout(10_000) {
            val queue = Channel<Runnable>(Channel.UNLIMITED)
            val ui = object : CoroutineDispatcher() {
                override fun dispatch(context: kotlin.coroutines.CoroutineContext,block: Runnable) {
                    if (!queue.trySend(block).isSuccess) Dispatchers.Default.dispatch(context,block)
                }
            }
            val allowRender = CompletableDeferred<Unit>()
            val attempts = AtomicInteger()
            val cache = ShelfCovers({ dir }) {
                allowRender.await()
                bitmap(if (attempts.incrementAndGet()==1) Color.RED else Color.GREEN)
            }
            val displayed = mutableListOf<Int?>()
            val observer = launch(ui) {
                cache.images("same").collect { displayed.add(it?.let(::color)) }
            }
            try {
                while (displayed.isEmpty()) queue.receive().run()
                assertEquals(listOf<Int?>(null),displayed)
                allowRender.complete(Unit)
                // Publication to both tiers has succeeded. Stall the actual UI delivery.
                val delivery = queue.receive()
                assertEquals(Color.RED,color(cache.cached("same")))
                cache.invalidate(null)
                assertFalse(file("same").exists())
                delivery.run()
                while (Color.GREEN !in displayed) queue.receive().run()
                assertEquals(listOf(null,null,Color.GREEN),displayed)
            } finally {
                queue.close()
                observer.cancel()
                while (true) (queue.tryReceive().getOrNull() ?: break).run()
                observer.join()
            }
        }
    }

    @Test fun alreadyVisibleObserverDropsOldCoverBeforeNewPixelsAreReady() = runBlocking {
        withTimeout(10_000) {
            val resume = CompletableDeferred<Unit>()
            var n = 0
            val cache = ShelfCovers({dir}) {
                if (++n == 1) bitmap(Color.RED) else { resume.await(); bitmap(Color.GREEN) }
            }
            val events = Channel<Int?>(Channel.UNLIMITED)
            val observing = launch { cache.images("doc").collect { events.send(it?.let(::color)) } }
            assertNull(events.receive())
            assertEquals(Color.RED,events.receive())
            cache.invalidate(null)
            assertNull(events.receive())
            assertFalse(file("doc").exists())
            resume.complete(Unit)
            assertEquals(Color.GREEN,events.receive())
            observing.cancelAndJoin()
        }
    }

    @Test fun firstOfflineInvalidationKeepsUnrelatedCoversWhenTheDiskReturns() = runBlocking {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("retry",0)
        val previous = ShelfCovers({ dir }) { bitmap(Color.RED) }
        previous.image("d")
        previous.image("e")
        val parked = File(dir.parentFile,"parked-cache")
        assertTrue(dir.renameTo(parked))
        dir.writeText("temporary obstruction")
        try {
            // No get/put before this invalidation in the newly started process.
            val cold = ShelfCovers({ dir },recovery={ prefs }) { bitmap(Color.BLUE) }
            withContext(Dispatchers.IO) { cold.invalidate("d") }
        } finally {
            assertEquals("temporary obstruction",dir.readText())
            assertTrue(dir.delete())
            assertTrue(parked.renameTo(dir))
        }
        val restarted = ShelfCovers({ dir },recovery={ prefs }) { bitmap(Color.GREEN) }
        assertEquals(setOf("d"),prefs.getStringSet("retire",null))
        assertEquals(Color.RED,color(restarted.image("e")))
        assertFalse(file("d").exists())
        assertEquals(Color.GREEN,color(restarted.image("d")))
        assertFalse(prefs.contains("retire"))
    }

    @Test fun failedWriteCannotSuppressLaterPerBookOrFullDiskInvalidationAcrossRestart() = runBlocking {
        for (full in listOf(false,true)) {
            val isolated = dir.resolve(if (full) "all" else "one")
            val covers = ShelfCovers({ isolated }) { bitmap(Color.RED) }
            covers.image("d")
            covers.image("e")
            val obstacle = isolated.resolve("interrupted.png")
            assertTrue(obstacle.mkdir())
            val ownSentinel = obstacle.resolve("test")
            ownSentinel.writeText("private fixture")
            assertEquals(Color.RED,color(covers.image("bad")))
            assertFalse(isolated.resolve("bad.png").exists())
            assertEquals("private fixture",ownSentinel.readText())
            assertTrue(ownSentinel.delete())
            assertTrue(obstacle.delete())
            covers.invalidate(if (full) null else "d")
            val d = isolated.resolve("d.png")
            val e = isolated.resolve("e.png")
            println("SHELF_IO full=$full d_stale=${d.exists()} e_exists=${e.exists()} count=${isolated.list()!!.size}")
            assertFalse(d.exists())
            assertEquals(!full,e.exists())
            assertEquals(if (full) 0 else 1,isolated.list()!!.size)
            val restarted = ShelfCovers({ isolated }) { bitmap(Color.GREEN) }
            assertEquals(Color.GREEN,color(restarted.image("d")))
            assertEquals(if (full) Color.GREEN else Color.RED,color(restarted.image("e")))
        }
    }
}
