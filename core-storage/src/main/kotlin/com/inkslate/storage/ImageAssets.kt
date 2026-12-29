package com.inkslate.storage

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.*

data class StoredImage(val name: String,val width: Int,val height: Int)

/** Document-private immutable originals. Only the normalized crop lives in the page file. */
class ImageAssets(private val root: File,private val documentId: String) {
    init { require(documentId.matches(Regex("[A-Za-z0-9_-]{1,120}"))) }

    private fun folder(): File {
        val dir = File(root.canonicalFile,"documents/$documentId/assets")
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

    fun read(name: String,maxSide: Int = 2048): Bitmap {
        require(name.matches(Regex("[A-Za-z0-9_-]{1,120}[.]png"))) { "无效的图片文件名" }
        val image = File(folder(),name)
        require(image.canonicalFile == image && image.isFile) { "找不到笔记中的图片" }
        return decode(image,maxSide)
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
            Files.move(stage.toPath(),target.toPath(),StandardCopyOption.ATOMIC_MOVE)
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
                try {
                    Files.move(stage.toPath(),target.toPath(),StandardCopyOption.ATOMIC_MOVE)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(stage.toPath(),target.toPath())
                } catch (_: UnsupportedOperationException) {
                    Files.move(stage.toPath(),target.toPath())
                }
                StoredImage(name,image.width,image.height)
            } finally { stage.delete() }
        } finally { original.delete() }
    }
}
