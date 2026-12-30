package com.inkslate.storage

import android.graphics.Bitmap
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class PaperScope { PAGE, PAGE_AND_DEFAULT, ALL }

/** Reusable normalized originals live outside documents/, so a library restore
 * replaces notebook copies without deleting the user's local template choices. */
class PaperTemplates(private val root: File) {
    private val images = ImageAssets.templates(root)
    private val lock = Mutex()

    suspend fun names(): List<String> = withContext(Dispatchers.IO) {
        images.folder().listFiles().orEmpty()
            .filter { it.name.matches(assetNamePattern) && it.canonicalFile == it && it.isFile }
            .sortedWith(compareByDescending<File> { it.lastModified() }.thenBy { it.name })
            .map { it.name }
    }

    suspend fun import(open: () -> InputStream) = images.import(open)

    suspend fun preview(name: String): Bitmap = withContext(Dispatchers.IO) { images.read(name,320) }

    suspend fun delete(name: String) = withContext(Dispatchers.IO) {
        lock.withLock { Files.delete(images.source(name).toPath()) }
    }

    /** Called under the repository lock on IO. Reserve a fresh directory, so
     * rollback can never remove a paper already in use by a different book. */
    suspend fun createWithPaper(name: String,documentId: String,insert: suspend (String) -> Unit) {
        val assets = ImageAssets(root,documentId).folder().toPath()
        val book = assets.parent
        Files.createDirectories(book.parent)
        Files.createDirectory(book)
        var copy: String? = null
        try {
            copy = copyToDocument(name,documentId)
            insert(copy)
        } catch (failure: Throwable) {
            try {
                copy?.let { Files.deleteIfExists(assets.resolve(it)) }
                Files.deleteIfExists(assets)
                Files.deleteIfExists(book)
            } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    suspend fun copyToDocument(name: String,documentId: String): String = withContext(Dispatchers.IO) {
        lock.withLock { ImageAssets(root,documentId).copyPaper(images.source(name)) }
    }
}
