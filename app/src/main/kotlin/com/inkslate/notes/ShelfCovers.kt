package com.inkslate.notes

import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.core.content.edit
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** A shelf observer owns only its live document's revision. Generations survive a
 * same-ID restore while a decode is in progress, then disappear with the last card. */
internal class ShelfCovers(
    directory: () -> File,
    memoryBytes: Int = minOf(8L shl 20,Runtime.getRuntime().maxMemory()/32).toInt(),
    diskBytes: Long = 24L shl 20,
    recovery: (() -> SharedPreferences)? = null,
    private val render: suspend (String) -> Bitmap?
) {
    private class Watch {
        var readers = 0
        val revision = MutableStateFlow(0L)
    }

    private class Delivery(val watch: Watch,val stamp: Long,val pixels: Bitmap?)

    private val gate = Any()
    private val watchers = mutableMapOf<String,Watch>()
    private val renders = Semaphore(1)
    private val disk = CoverDisk(directory,diskBytes,recovery)
    private val memory = object : LruCache<String,Bitmap>(memoryBytes) {
        override fun sizeOf(key: String,value: Bitmap) = value.allocationByteCount
    }
    internal fun cached(id: String): Bitmap? = memory.get(id)

    fun images(id: String): Flow<Bitmap?> = flow {
        require(id.matches(Regex("[A-Za-z0-9_-]{1,120}")))
        val watch = synchronized(gate) { watchers.getOrPut(id,::Watch).also { it.readers++ } }
        try {
            watch.revision.collect { stamp ->
                val hit = synchronized(gate) {
                    if (stamp != watch.revision.value) return@collect
                    cached(id)?.also { disk.touch(id) } ?: disk.read(id)?.also { memory.put(id,it) }
                }
                emit(Delivery(watch,stamp,hit))
                if (hit == null) {
                    val fresh = renders.withPermit {
                        if (stamp != watch.revision.value) return@withPermit null
                        cached(id) ?: generate(id,watch,stamp)
                    }
                    if (fresh != null) emit(Delivery(watch,stamp,fresh))
                }
            }
        } finally {
            synchronized(gate) { if (--watch.readers == 0) watchers.remove(id) }
        }
    }.flowOn(Dispatchers.IO).buffer(0).transform { delivery ->
        // Even a rendezvous handoff can already be queued on a busy UI thread
        // when restore/purge retires the image. Check again on the receiving side.
        if (delivery.watch.revision.value == delivery.stamp) emit(delivery.pixels)
    }

    private suspend fun generate(id: String,watch: Watch,stamp: Long): Bitmap? {
        // No cache lock during document access, PDF rendering or compression.
        val bitmap = try { render(id) }
            catch (e: CancellationException) { currentCoroutineContext().ensureActive(); null }
            catch (_: Exception) { null }
            catch (_: OutOfMemoryError) { null }
            catch (_: StackOverflowError) { null } ?: return null
        currentCoroutineContext().ensureActive()
        if (watch.revision.value != stamp) return null
        val bytes = try {
            ByteArrayOutputStream().use { out ->
                if (bitmap.compress(Bitmap.CompressFormat.PNG,100,out)) out.toByteArray() else null
            }
        } catch (_: Exception) { null } catch (_: OutOfMemoryError) { null }
        currentCoroutineContext().ensureActive()
        synchronized(gate) {
            if (watch.revision.value != stamp) return null
            if (bytes != null) disk.put(id,bytes)
            memory.put(id,bitmap)
            return bitmap
        }
    }

    /** IO thread. Invalidate both tiers and any in-flight publication under the same gate. */
    fun invalidate(id: String?) = synchronized(gate) {
        if (id == null) {
            memory.evictAll()
            watchers.values.forEach { it.revision.value++ }
        } else {
            memory.remove(id)
            watchers[id]?.let { it.revision.value++ }
        }
        disk.remove(id)
    }
}

/** Only accessed from ShelfCovers' gate, never from the UI or renderer thread.
 * A bad disk cache must not turn an otherwise valid note save into an error. */
private class CoverDisk(directory: () -> File,private val limit: Long,recovery: (() -> SharedPreferences)?) {
    private val dir by lazy { directory().let { it.parentFile!!.canonicalFile.resolve(it.name) } }
    private val prefs by lazy { recovery?.invoke() }
    private var latest = 0L
    private var initialized = false
    private val pending = mutableSetOf<String>()
    private var recovered = false
    private var persisted = false

    // Only an actual failed deletion needs a durable retry. A failed read or
    // encode must never disable subsequent invalidations. "*" cannot be a book ID.
    private fun loadPending() {
        if (recovered) return
        val previous = prefs?.getStringSet("retire",emptySet()).orEmpty()
        pending.addAll(previous)
        persisted = previous.isNotEmpty()
        recovered = true
    }

    private fun retirePending() {
        if (pending.isEmpty()) return
        if ("*" in pending) {
            val files = dir.listFiles() ?: throw IOException("缩略图目录读取失败")
            for (file in files) if (file.isFile && file.canonicalFile == file) Files.deleteIfExists(file.toPath())
        } else for (id in pending) Files.deleteIfExists(target(id).toPath())
        pending.clear()
        if (persisted) {
            prefs?.edit(commit = true) { remove("retire") }
            persisted = false
        }
    }

    private fun retryLater() {
        initialized = false
        if (pending.isEmpty()) return
        if (!recovered || pending.size > 384) {
            pending.clear()
            pending.add("*")
        }
        try {
            prefs?.edit(commit = true) { putStringSet("retire",pending.toSet()) }
            persisted = true
        } catch (_: Exception) { /* Retry in memory if both storage tiers are unavailable. */ }
    }

    private inline fun access(block: () -> Unit) {
        try {
            // The cache volume itself can be unavailable on our first operation.
            // Recover the exact pending IDs before checking that directory.
            loadPending()
            if (dir.canonicalFile != dir) throw IOException("无效的缩略图目录")
            if (!dir.isDirectory) {
                Files.createDirectories(dir.toPath())
                initialized = false
            }
            retirePending()
            if (!initialized) {
                trim(0)
                initialized = true
            }
            block()
        } catch (_: Exception) { retryLater() }
        catch (_: OutOfMemoryError) { initialized = false }
    }

    private fun target(id: String): File {
        require(id.matches(Regex("[A-Za-z0-9_-]{1,120}")))
        return dir.resolve("$id.png").also { require(it.canonicalFile == it) }
    }
    private fun mark(file: File) {
        latest = maxOf(System.currentTimeMillis(),latest+1)
        if (!file.setLastModified(latest)) throw IOException("缩略图时间写入失败")
    }
    private fun trim(extra: Long) {
        val files = dir.listFiles() ?: throw IOException("缩略图目录读取失败")
        val entries = files.filter { file ->
            if (!file.isFile || file.canonicalFile != file) throw IOException("缩略图目录含非缓存项")
            val valid = file.extension == "png"
            if (!valid) Files.deleteIfExists(file.toPath())
            valid
        }.sortedBy { it.lastModified() }
        latest = maxOf(latest,entries.lastOrNull()?.lastModified() ?: 0L)
        var size = extra + entries.sumOf { it.length() }
        var count = entries.size + if (extra>0) 1 else 0
        for (oldest in entries) {
            if (size <= limit && count <= 384) break
            size -= oldest.length()
            count--
            Files.deleteIfExists(oldest.toPath())
        }
    }
    fun touch(id: String) = access { target(id).takeIf { it.isFile }?.let(::mark) }

    fun read(id: String): Bitmap? {
        access {
            val file = target(id)
            if (file.isFile) {
                val info = BitmapFactory.Options().apply { inJustDecodeBounds=true }
                BitmapFactory.decodeFile(file.path,info)
                if (info.outMimeType == "image/png" && info.outWidth in 1..256 && info.outHeight in 1..256) {
                    BitmapFactory.decodeFile(file.path)?.let { mark(file); return it }
                }
                Files.deleteIfExists(file.toPath())
            }
        }
        return null
    }

    fun put(id: String,bytes: ByteArray) = access {
        if (bytes.size > limit) return@access
        val file = target(id)
        trim(bytes.size.toLong())
        val stage = File.createTempFile("cover-",".tmp",dir)
        try {
            stage.outputStream().use { it.write(bytes); it.fd.sync() }
            Files.move(stage.toPath(),file.toPath(),ATOMIC_MOVE,REPLACE_EXISTING)
            mark(file)
        } finally { stage.delete() }
    }

    fun remove(id: String?) {
        pending.add(id ?: "*")
        access {}
    }
}
