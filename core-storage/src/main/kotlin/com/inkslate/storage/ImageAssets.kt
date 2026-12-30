package com.inkslate.storage

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.*

data class StoredImage(val name: String,val width: Int,val height: Int)

/** Document-private immutable originals. Only the normalized crop lives in the page file. */
class ImageAssets private constructor(
    private val root: File,
    private val location: File,
    private val atomicMove: (Path,Path) -> Unit
) {
    internal constructor(root: File,documentId: String,move: (Path,Path) -> Unit) :
        this(root,File("documents/$documentId/assets"),move) { require(documentId.matches(validId)) }

    constructor(root: File,documentId: String) : this(root,documentId,::moveImage)

    internal companion object {
        fun templates(root: File) = ImageAssets(root,File("paper-templates"),::moveImage)
    }

    internal fun folder(): File {
        val dir = root.canonicalFile.resolve(location)
        require(dir.canonicalFile == dir) { "无效的图片目录" }
        return dir
    }

    /** IO only. Decode straight to the bounded target, including the source EXIF orientation. */
    private fun decode(file: File,maxSide: Int): Bitmap {
        require(maxSide in 1..2048)
        try {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder,info,_ ->
                val width = info.size.width
                val height = info.size.height
                require(width > 0 && height > 0 && width.toLong()*height <= 320_000_000L) { "图片像素超限" }
                val ratio = minOf(1.0,maxSide.toDouble()/max(width,height))
                decoder.setTargetSize(max(1,(width*ratio).roundToInt()),max(1,(height*ratio).roundToInt()))
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
            }.also { check(max(it.width,it.height) <= maxSide) }
        } catch (e: OutOfMemoryError) {
            throw IOException("内存不足，试试更小的图片",e)
        }
    }

    internal fun source(name: String): File {
        require(name.matches(assetNamePattern)) { "无效的图片文件名" }
        val image = File(folder(),name)
        require(image.canonicalFile == image && image.isFile) { "找不到笔记中的图片" }
        return image
    }

    fun read(name: String,maxSide: Int = 2048): Bitmap = decode(source(name),maxSide)

    /** Copy normalized bytes, never an alias to the template. Reusing one private
     * name across pages also lets the PDF writer share a single image object. */
    internal suspend fun copyPaper(file: File): String {
        val dir = folder()
        Files.createDirectories(dir.toPath())
        val stage = File.createTempFile("paper-",".tmp",dir)
        try {
            val hash = stage.outputStream().use { output ->
                val digest = file.inputStream().use { it.transferChecked(output,64L*1024*1024).second }
                output.fd.sync()
                digest
            }
            validatePaper(stage)
            val name = "paper-$hash.png"
            val target = File(dir,name)
            currentCoroutineContext().ensureActive()
            if (target.exists()) {
                require(source(name).sha() == hash) { "已有底图损坏，请先恢复备份" }
            } else publish(stage.toPath(),target.toPath())
            return name
        } finally { stage.delete() }
    }

    private fun publish(stage: Path,target: Path,vararg fallback: StandardCopyOption) {
        fun checkTarget() {
            if (!Files.notExists(target,LinkOption.NOFOLLOW_LINKS)) throw FileAlreadyExistsException(target.toString())
        }
        checkTarget()
        try {
            atomicMove(stage,target)
            return
        } catch (_: AtomicMoveNotSupportedException) {
            // This file system cannot move the staged PNG atomically.
        } catch (_: UnsupportedOperationException) {
            // The provider does not implement ATOMIC_MOVE.
        }
        // A different writer may have claimed this name during the failed move.
        checkTarget()
        Files.move(stage,target,*fallback)
    }

    suspend fun store(bitmap: Bitmap): StoredImage = withContext(Dispatchers.IO) {
        require(bitmap.width in 1..2048 && bitmap.height in 1..2048)
        val dir = folder()
        Files.createDirectories(dir.toPath())
        val name = UUID.randomUUID().toString()+".png"
        val target = File(dir,name)
        val stage = File(dir,"$name.tmp")
        check(!target.exists() && stage.createNewFile())
        try {
            stage.outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG,100,it))
                it.fd.sync()
            }
            ensureActive()
            publish(stage.toPath(),target.toPath(),StandardCopyOption.REPLACE_EXISTING)
            StoredImage(name,bitmap.width,bitmap.height)
        } finally { stage.delete() }
    }

    suspend fun import(open: () -> InputStream): StoredImage = withContext(Dispatchers.IO) {
        val parent = folder()
        Files.createDirectories(parent.toPath())
        val name = UUID.randomUUID().toString()+".png"
        val target = File(parent,name)
        val stage = File(parent,"$name.tmp")
        val original = File.createTempFile("incoming-",".tmp",parent)
        try {
            open().use { input ->
                original.outputStream().use { copy ->
                    var count = 0L
                    val bytes = ByteArray(32*1024)
                    while (true) {
                        ensureActive()
                        val n = input.read(bytes)
                        if (n < 0) break
                        count += n
                        require(count <= 64L*1024*1024) { "图片文件超过 64 MB" }
                        copy.write(bytes,0,n)
                    }
                }
            }
            ensureActive()
            val image = decode(original,2048)
            ensureActive()
            check(!target.exists() && stage.createNewFile())
            try {
                FileOutputStream(stage).use { stream ->
                    check(image.compress(Bitmap.CompressFormat.PNG,100,stream)) { "图片写入失败" }
                    stream.flush()
                    stream.fd.sync()
                }
                ensureActive()
                publish(stage.toPath(),target.toPath())
                StoredImage(name,image.width,image.height)
            } finally { stage.delete() }
        } finally { original.delete() }
    }
}

private fun moveImage(from: Path,to: Path) {
    Files.move(from,to,StandardCopyOption.ATOMIC_MOVE)
}

/** Paper copies must be the normalized PNG, including when supplied by a ZIP. */
internal fun validatePaper(file: File) {
    require(file.isFile && file.length() in 1L..64L*1024*1024 && file.canonicalFile == file)
    try {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder,info,_ ->
            require(info.mimeType == "image/png" && info.size.width in 1..2048 && info.size.height in 1..2048) {
                "纸张底图格式或尺寸错误"
            }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetSampleSize(32)
        }
    } catch (e: OutOfMemoryError) {
        throw IOException("内存不足，无法校验底图",e)
    }
}
