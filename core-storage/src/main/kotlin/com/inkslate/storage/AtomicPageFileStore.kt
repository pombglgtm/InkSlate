package com.inkslate.storage

import com.inkslate.canvas.PageCodec
import com.inkslate.canvas.PageScene
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.*

enum class LoadStatus { MISSING, OK, RECOVERED, DAMAGED }
data class PageRead(val scene: PageScene?, val status: LoadStatus)

class AtomicPageFileStore(private val root: File) {
    private fun safe(id: String): String {
        require(id.matches(Regex("[A-Za-z0-9_-]{1,120}")))
        return id
    }
    private fun doc(document: String) = File(root,"documents/${safe(document)}")
    private fun file(document: String,page: String) = File(doc(document),"pages/${safe(page)}.bin")

    private fun valid(file: File, page: String): PageScene? {
        if (!file.isFile || file.length() !in 17L..PageCodec.MAX_BYTES.toLong()) return null
        return try {
            PageCodec.decode(file.readBytes()).takeIf { it.pageId == page }
        } catch (_: IllegalArgumentException) { null }
          catch (_: IllegalStateException) { null }
          catch (_: IndexOutOfBoundsException) { null }
          catch (_: IOException) { null }
    }

    @Synchronized fun read(document: String,page: String): PageRead {
        val main = file(document,page)
        val bak = File("$main.bak")
        valid(main,page)?.let { return PageRead(it,LoadStatus.OK) }
        valid(bak,page)?.let { return PageRead(it,LoadStatus.RECOVERED) }
        return PageRead(null,if (main.exists() || bak.exists()) LoadStatus.DAMAGED else LoadStatus.MISSING)
    }

    private fun replace(tmp: File,to: File) {
        try {
            Files.move(tmp.toPath(),to.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            // The other validated generation stays in place through the non-atomic replacement.
            Files.move(tmp.toPath(),to.toPath(),StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun synced(target: File,write: (FileOutputStream) -> Unit) {
        FileOutputStream(target).use { out -> write(out); out.flush(); out.fd.sync() }
    }

    @Synchronized fun write(document: String,scene: PageScene) {
        val main = file(document,scene.pageId)
        val tmp = File("$main.tmp")
        val bak = File("$main.bak")
        val stage = File("$main.bak.tmp")
        Files.createDirectories(main.parentFile!!.toPath())
        Files.createDirectories(File(doc(document),"assets").toPath())
        val state = read(document,scene.pageId).status
        check(state != LoadStatus.DAMAGED) { "页面及备份均损坏，保留原文件" }
        val bytes = PageCodec.encode(scene)
        synced(tmp) { it.write(bytes) }
        if (state == LoadStatus.OK) {
            synced(stage) { out -> main.inputStream().use { it.copyTo(out) } }
            replace(stage,bak)
        }
        replace(tmp,main)
    }

    @Synchronized fun deletePage(document: String,page: String) {
        val main = file(document,page)
        listOf("",".bak",".tmp",".bak.tmp").forEach { Files.deleteIfExists(File("$main$it").toPath()) }
    }
    @Synchronized fun deleteDocument(document: String) {
        val folder = doc(document)
        if (folder.isDirectory) check(folder.deleteRecursively())
    }
}
