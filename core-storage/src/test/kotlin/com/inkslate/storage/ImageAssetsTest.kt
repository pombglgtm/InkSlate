package com.inkslate.storage

import android.graphics.*
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImageAssetsTest {
    private val root = RuntimeEnvironment.getApplication().filesDir
    private val folder = root.resolve("documents/book/assets")
    private val files = ImageAssets(root,"book")

    private fun image(width: Int,height: Int,format: Bitmap.CompressFormat): ByteArray {
        val bitmap = Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.RED)
        Canvas(bitmap).drawRect(width/2f,0f,width.toFloat(),height.toFloat(),Paint().apply { color = Color.BLUE })
        val sink = ByteArrayOutputStream()
        assertTrue(bitmap.compress(format,100,sink))
        return sink.toByteArray()
    }

    @Test fun bothPngWritersPublishInPlaceWhenAtomicMoveIsUnsupported() = runBlocking {
        val bytes = image(40,20,Bitmap.CompressFormat.PNG)
        val bitmap = checkNotNull(BitmapFactory.decodeByteArray(bytes,0,bytes.size))
        val saved = mutableSetOf<String>()
        for (failure in listOf(AtomicMoveNotSupportedException("from","to","unsupported"),
            UnsupportedOperationException("ATOMIC_MOVE"))) {
            var attempts = 0
            val assets = ImageAssets(root,"book") { from,to ->
                assertEquals(to.parent,from.parent)
                assertEquals(folder.canonicalFile,to.parent.toFile())
                attempts++
                throw failure
            }
            for (entry in listOf(assets.store(bitmap),assets.import { bytes.inputStream() })) {
                assertTrue(saved.add(entry.name))
                assertEquals(Color.RED,files.read(entry.name).getPixel(0,0))
            }
            assertEquals(2,attempts)
            assertEquals(saved,folder.list()!!.toSet())
        }
    }

    @Test fun imageMoveIoFailureIsPropagatedWithoutFallbackOrTemporaryFiles() = runBlocking {
        val bytes = image(40,20,Bitmap.CompressFormat.PNG)
        val bitmap = checkNotNull(BitmapFactory.decodeByteArray(bytes,0,bytes.size))
        val failure = IOException("write failed")
        val assets = ImageAssets(root,"book") { _,_ -> throw failure }
        for (result in listOf(runCatching { assets.store(bitmap) },runCatching { assets.import { bytes.inputStream() } })) {
            val error = result.exceptionOrNull()
            assertTrue(error is IOException)
            assertEquals(failure.message,error?.message)
        }
        assertTrue(folder.list()!!.isEmpty())
    }

    @Test fun fallbackRejectsAnAssetCreatedAfterStagingAndCleansOnlyOwnedFiles() = runBlocking {
        val bytes = image(40,20,Bitmap.CompressFormat.PNG)
        val bitmap = checkNotNull(BitmapFactory.decodeByteArray(bytes,0,bytes.size))
        assertTrue(folder.mkdirs())
        val other = folder.resolve("other.tmp").apply { writeText("unrelated") }
        val targets = mutableListOf<java.io.File>()
        val assets = ImageAssets(root,"book") { from,to ->
            assertTrue(from.toFile().length() > 0)
            targets.add(to.toFile().apply { writeText("existing image") })
            throw AtomicMoveNotSupportedException(from.toString(),to.toString(),"unsupported")
        }
        val stored = runCatching { assets.store(bitmap) }
        val imported = runCatching { assets.import { bytes.inputStream() } }
        assertEquals(2,targets.size)
        for (target in targets) assertEquals("existing image",target.readText())
        assertTrue(stored.exceptionOrNull() is FileAlreadyExistsException)
        assertTrue(imported.exceptionOrNull() is FileAlreadyExistsException)
        assertEquals("unrelated",other.readText())
        assertEquals((targets+other).toSet(),folder.listFiles()!!.toSet())
    }

    @Test fun largeImagesUseCappedPrivatePngAndDecodeSmallerCopies() = runBlocking {
        val bytes = image(6144,768,Bitmap.CompressFormat.PNG)
        val saved = files.import { bytes.inputStream() }
        assertEquals(2048,saved.width)
        assertEquals(256,saved.height)
        assertEquals(listOf(saved.name),folder.list()!!.toList())
        assertTrue(saved.name.matches(Regex("[a-f0-9-]+[.]png")))
        assertArrayEquals(byteArrayOf(-119,80,78,71),folder.resolve(saved.name).readBytes().take(4).toByteArray())
        val small = ImageAssets(root,"book").read(saved.name,512)
        assertEquals(512,small.width)
        assertEquals(64,small.height)
        assertEquals(Color.BLUE,small.getPixel(420,0))
        assertTrue(runCatching { ImageAssets(root,"other").read(saved.name) }.isFailure)
        assertTrue(runCatching { ImageAssets(root,"../book") }.isFailure)
        listOf("../source.pdf","../../other/assets/"+saved.name,"C:/a.png","x\\y.png").forEach {
            assertTrue(runCatching { files.read(it) }.exceptionOrNull() is IllegalArgumentException)
        }
    }

    @Test fun orientationSixJpegIsTurnedBeforePersisting() = runBlocking {
        val bytes = image(100,40,Bitmap.CompressFormat.JPEG)
        // EXIF APP1, big endian TIFF, primary IFD tag 0x112 = 6 (90 degrees clockwise).
        val app1 = byteArrayOf(-1,-31,0,34,69,120,105,102,0,0,77,77,0,42,0,0,0,8,
            0,1,1,18,0,3,0,0,0,1,0,6,0,0,0,0,0,0)
        val turned = bytes.copyOfRange(0,2)+app1+bytes.copyOfRange(2,bytes.size)
        val saved = files.import { turned.inputStream() }
        val bitmap = files.read(saved.name)
        assertEquals(40,bitmap.width)
        assertEquals(100,bitmap.height)
        assertTrue(Color.red(bitmap.getPixel(10,10)) > 240)
        assertTrue(Color.blue(bitmap.getPixel(10,90)) > 240)
    }

    @Test fun invalidOrInterruptedInputNeverPublishesAndKeepsExistingAsset() = runBlocking {
        val bytes = image(40,20,Bitmap.CompressFormat.PNG)
        val saved = files.import { bytes.inputStream() }
        assertTrue(runCatching { files.import { byteArrayOf(1,2,3).inputStream() } }.isFailure)
        val broken = object : InputStream() {
            override fun read(): Int = throw IOException("interrupted stream")
        }
        assertTrue(runCatching { files.import { broken } }.exceptionOrNull() is IOException)
        assertEquals(listOf(saved.name),folder.list()!!.toList())
        assertEquals(Color.RED,files.read(saved.name).getPixel(0,0))
    }
}
