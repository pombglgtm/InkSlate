package com.inkslate.storage

import com.inkslate.canvas.PageCodec
import com.inkslate.canvas.PageScene
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.*

enum class LoadStatus { MISSING, OK, RECOVERED, DAMAGED, RESCUED }

/** Thrown only after the new revision has been synced and verified outside the damaged pair. */
class DamagedPageException internal constructor(val pageId: String) :
    IOException("原件及备份损坏，已保留原件并另存本页恢复副本")
data class PageRead(val scene: PageScene?, val status: LoadStatus)

class AtomicPageFileStore internal constructor(
    internal val root: File,
    private val atomicMove: (Path,Path) -> Unit
) {
    constructor(root: File) : this(root,{ from,to ->
        Files.move(from,to,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
    })

    private fun safe(id: String): String {
        require(id.matches(Regex("[A-Za-z0-9_-]{1,120}")))
        return id
    }
    private fun doc(document: String) = File(root,"documents/${safe(document)}")
    private fun file(document: String,page: String) = File(doc(document),"pages/${safe(page)}.bin")

    internal fun storedPages(document: String): Set<String> {
        val directory = File(doc(document),"pages")
        if (!directory.exists()) return emptySet()
        val pattern = Regex("([A-Za-z0-9_-]{1,120})[.]bin(?:[.]recovery[.]bin)?(?:[.]bak)?")
        return (directory.list() ?: throw IOException("无法读取页面目录")).mapNotNullTo(mutableSetOf()) {
            pattern.matchEntire(it)?.groupValues?.get(1)
        }
    }

    private fun valid(file: File, page: String): PageScene? {
        if (!file.isFile || file.length() !in 17L..PageCodec.MAX_BYTES.toLong()) return null
        return try {
            PageCodec.decode(file.readBytes()).takeIf { it.pageId == page }
        } catch (_: RuntimeException) {
            // Includes malformed CBOR, unsupported headers and invalid numeric or ID fields.
            null
        } catch (_: IOException) { null }
    }

    private fun readPair(main: File,page: String): PageRead {
        val bak = File("$main.bak")
        valid(main,page)?.let { return PageRead(it,LoadStatus.OK) }
        valid(bak,page)?.let { return PageRead(it,LoadStatus.RECOVERED) }
        return PageRead(null,if (main.exists() || bak.exists()) LoadStatus.DAMAGED else LoadStatus.MISSING)
    }

    private fun rescue(main: File) = File("$main.recovery.bin")

    @Synchronized fun read(document: String,page: String): PageRead {
        val main = file(document,page)
        val normal = readPair(main,page)
        if (normal.scene != null) return normal
        val recovery = readPair(rescue(main),page)
        if (recovery.scene != null) return PageRead(recovery.scene,LoadStatus.RESCUED)
        return if (recovery.status == LoadStatus.DAMAGED) recovery else normal
    }

    private fun replace(tmp: File,to: File) {
        try {
            atomicMove(tmp.toPath(),to.toPath())
            return
        } catch (_: AtomicMoveNotSupportedException) {
            // Some providers reject atomic moves, others reject replacing an existing destination.
        } catch (_: java.nio.file.FileAlreadyExistsException) {
            // REPLACE_EXISTING can be ignored in conjunction with ATOMIC_MOVE.
        } catch (_: UnsupportedOperationException) {
            // The file system does not implement this copy option.
        }
        // Never remove the last good copy. For a first write, create a recovery generation too.
        if (to.name.endsWith(".bin") && !to.exists() && !File("$to.bak").exists()) {
            val stage = File("$to.bak.tmp")
            synced(stage) { out -> tmp.inputStream().use { it.copyTo(out) } }
            Files.move(stage.toPath(),File("$to.bak").toPath(),StandardCopyOption.REPLACE_EXISTING)
        }
        Files.move(tmp.toPath(),to.toPath(),StandardCopyOption.REPLACE_EXISTING)
    }

    private fun synced(target: File,write: (FileOutputStream) -> Unit) {
        FileOutputStream(target).use { out -> write(out); out.flush(); out.fd.sync() }
    }

    @Synchronized fun write(document: String,scene: PageScene) {
        val main = file(document,scene.pageId)
        Files.createDirectories(main.parentFile!!.toPath())
        Files.createDirectories(File(doc(document),"assets").toPath())
        val state = readPair(main,scene.pageId).status
        val bytes = PageCodec.encode(scene)
        if (state == LoadStatus.DAMAGED) {
            // Never promote corrupt originals to backup or silently discard the in-memory edit.
            val alternate = rescue(main)
            writePair(alternate,readPair(alternate,scene.pageId).status,bytes)
            if (valid(alternate,scene.pageId) != scene) throw IOException("恢复副本校验失败")
            throw DamagedPageException(scene.pageId)
        }
        writePair(main,state,bytes)
    }

    private fun writePair(main: File,state: LoadStatus,bytes: ByteArray) {
        val tmp = File("$main.tmp")
        val bak = File("$main.bak")
        val stage = File("$main.bak.tmp")
        synced(tmp) { it.write(bytes) }
        if (state == LoadStatus.OK) {
            synced(stage) { out -> main.inputStream().use { it.copyTo(out) } }
            replace(stage,bak)
        }
        replace(tmp,main)
    }

    @Synchronized fun deletePage(document: String,page: String) {
        val main = file(document,page)
        for (generation in listOf(main,rescue(main))) {
            listOf("",".bak",".tmp",".bak.tmp").forEach { Files.deleteIfExists(File("$generation$it").toPath()) }
        }
    }
    @Synchronized fun deleteDocument(document: String) {
        val folder = doc(document)
        if (folder.isDirectory) check(folder.deleteRecursively())
    }
}
