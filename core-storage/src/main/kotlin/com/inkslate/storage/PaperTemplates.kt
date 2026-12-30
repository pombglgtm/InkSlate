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

    suspend fun copyToDocument(name: String,documentId: String): String = withContext(Dispatchers.IO) {
        lock.withLock { ImageAssets(root,documentId).copyPaper(images.source(name)) }
    }
}
