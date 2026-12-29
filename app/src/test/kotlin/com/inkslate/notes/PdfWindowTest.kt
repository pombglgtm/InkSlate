package com.inkslate.notes

import com.inkslate.canvas.*
import com.inkslate.pdf.*
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import java.io.File
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33],application=InkApplication::class,shadows=[SoftwarePdf::class,SoftwarePage::class])
class PdfWindowTest {
    private fun tiles(): PdfTiles {
        val file = File(RuntimeEnvironment.getApplication().cacheDir,"window.pdf")
        PDDocument().use {
            it.addPage(PDPage(PDRectangle(595f,842f)))
            it.save(file)
        }
        return PdfTiles(file,PdfMemory(512,512L*1024*1024))
    }

    @Test fun simultaneousViewsShareOneSerialPageAndRetireOnlyTheirOwnKeys() = runBlocking {
        tiles().use { tiles ->
            val main = PdfWindow()
            val dock = PdfWindow(dock=true)
            fun plan(owner: PdfWindow,scale: Float,offset: Int) = tiles.plan(listOf(PdfViewport(0,595f,842f,
                ViewportTransform(scale,Vec2(-offset.toFloat(),-offset.toFloat()),extended=true))),
                800,if (owner.dock) 400 else 900,owner,true)
            val first = plan(main,2f,65)
            val lower = plan(dock,6f,830)
            val keys = (first+lower).distinct()
            assertTrue(keys.filter { !it.preview }.sumOf { it.bytes } <= tiles.memory.detail)
            assertTrue(keys.filter { it.preview }.sumOf { it.bytes } <= tiles.memory.previews)
            withTimeout(10000) {
                awaitAll(async { tiles.load(first) {} },async { tiles.load(lower) {} },
                    async { tiles.thumbnail(0,64,90) })
            }
            assertTrue(keys.all { tiles.peek(it) != null })
            val previous = lower.filterNot { it.preview }
            val replacement = plan(dock,6f,1201)
            assertTrue(first.all { tiles.peek(it) != null })
            assertTrue(previous.all { tiles.peek(it) == null })
            tiles.load(previous) {}
            assertTrue(previous.all { tiles.drawable(it) == null })
            tiles.load(replacement) {}
            assertTrue(replacement.all { tiles.peek(it) != null })
            tiles.release(dock)
            assertTrue(replacement.filterNot { it.preview }.all { tiles.peek(it) == null })
            assertTrue(first.all { tiles.peek(it) != null })
            tiles.release(main)
            assertTrue(keys.all { tiles.peek(it) == null })
        }
    }

    @Test fun highestZoomFallsBackInsideJointBudgetAndQualityChangeRetiresBoth() = runBlocking {
        tiles().use { tiles ->
            val main = PdfWindow()
            val dock = PdfWindow(dock=true)
            val views = PdfQuality.entries.flatMap { level ->
                tiles.setQuality(level)
                val upper = PdfViewport(0,595f,842f,ViewportTransform(12f,Vec2(-2000f,-5200f)))
                val lower = upper.copy(transform=ZoomBox(Vec2(300f,420f),4f).transform(upper.transform,Vec2(2800f,590f)))
                val a = tiles.plan(listOf(upper),2800,1210,main,true)
                val b = tiles.plan(listOf(lower),2800,590,dock,true)
                assertTrue(b.any { !it.preview })
                assertTrue((a+b).all { it.bytes <= tiles.memory.inFlight })
                assertTrue((a+b).filterNot { it.preview }.sumOf { it.bytes } <= tiles.memory.detail)
                assertTrue((a+b).filter { it.preview }.sumOf { it.bytes } <= tiles.memory.previews)
                a+b
            }
            tiles.setQuality(PdfQuality.STANDARD)
            tiles.load(views) { fail("a retired request was published") }
            assertTrue(views.all { tiles.peek(it) == null })
        }
    }
}
