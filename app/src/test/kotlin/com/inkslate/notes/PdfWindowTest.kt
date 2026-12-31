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

    @Test fun crossingAOnePixelBudgetCliffCannotToggleTheLevelOnEveryInputSample() {
        fun exercise(heap: Int,w: Int,h: Int,scale: Float,x: Float,y: Float,cliff: Boolean) {
            val view = PdfViewport(0,595f,842f,ViewportTransform(scale,Vec2(x,y)))
            val memory = PdfMemory(heap,Long.MAX_VALUE)
            PdfTiles(File("plan-only.pdf"),memory).use { pdf ->
                pdf.setQuality(PdfQuality.ULTRA)
                fun move(dy: Int): List<PdfTileKey> {
                    val frame = view.copy(transform=view.transform.pan(Vec2(0f,dy.toFloat())))
                    val result = pdf.request(listOf(frame),w,h)
                    val visible = result.visible.filterNot { it.preview }
                    val all = visible+result.overscan
                    assertTrue(all.sumOf { it.bytes }<=memory.detail)
                    assertEquals(all.size,all.distinct().size)
                    assertTrue(visible.isNotEmpty())
                    return visible
                }
                val before = move(0)
                val after = move(1)
                val width = after.first().fullWidth
                if (cliff) {
                    assertTrue(before.first().fullWidth>width)
                    // Cost the complete next row at the *old* level, with its real apron.
                    val free = PdfMemory(512,Long.MAX_VALUE)
                    val candidate = free.plan(listOf(view.copy(transform=view.transform.pan(Vec2(0f,1f)))),
                        w,h,PdfQuality.ULTRA).filterNot { it.preview }
                    assertTrue(candidate.sumOf { it.bytes }>memory.detail)
                    assertEquals(before.first().fullWidth,candidate.first().fullWidth)
                } else assertEquals(before.first().fullWidth,width)
                var last = after
                var hits = 0
                var total = 0
                repeat(40) {
                    val next = move(it%2)
                    assertEquals(width,next.first().fullWidth)
                    total += next.size
                    hits += next.count { key -> key in last }
                    last = next
                }
                println("BOUNDARY heap=$heap x=$x y=$y s=$scale first=${before.size}/${before.sumOf { it.bytes }} "+
                    "next=${after.size}/${after.sumOf { it.bytes }} width=${before.first().fullWidth}->$width hits=$hits/$total")
                assertTrue(hits*100>=85*total)
                if (cliff) {
                    // A different viewport size resets the downshift.
                    val reset = pdf.request(listOf(view),w/2,h/2).visible.first { !it.preview }
                    assertEquals(before.first().fullWidth,reset.fullWidth)
                }
            }
        }
        for (heap in listOf(384,512)) {
            exercise(heap,2800,1800,8f,-1129f,-2414f,false)
            exercise(heap,2560,1600,5.05f,-222.375f,-1176.05f,false)
        }
        exercise(256,2800,1800,6.1f,-511.75f,-1657.1f,false)
        exercise(256,2800,1800,6.1f,-511.75f,-1428.1f,true)
    }

    @Test fun twoDocumentsAndZoomWindowsShareTheRealBudgetThroughAnAnchorChange() {
        for (heap in listOf(192,256,384,512)) {
            val memory = PdfMemory(heap/2,(heap.toLong() shl 20)/2)
            val pair = List(2) { PdfTiles(File("budget-$it.pdf"),memory) }
            try {
                val bytes = pair.mapIndexed { index,pdf ->
                    val upper = PdfWindow()
                    val lower = PdfWindow(true)
                    val views = listOf(
                        PdfViewport(index,595f,842f,ViewportTransform(3.5f,Vec2(-520.375f,-2224.25f))),
                        PdfViewport(index+2,595f,842f,ViewportTransform(3.5f,Vec2(-520.375f,746.75f))))
                    pdf.setQuality(PdfQuality.ULTRA)
                    val dock = listOf(views[0].copy(transform=ViewportTransform(14f,Vec2(-3000f,-3400f),true)))
                    // Dock attaches before the main view has recomputed its two-thirds share.
                    val large = pdf.request(views,1509,1592,upper)
                    val attaching = pdf.request(dock,1509,460,lower,true)
                    fun combined(a: PdfWindowPlan,b: PdfWindowPlan): Long {
                        val detail = (a.visible+b.visible+b.overscan).distinct().filterNot { it.preview }
                        val previews = (a.visible+b.visible+b.prefetch).distinct().filter { it.preview }
                        assertTrue(detail.sumOf { it.bytes }<=memory.detail)
                        assertTrue(previews.sumOf { it.bytes }<=memory.previews)
                        assertTrue((detail+previews).all { it.bytes<=memory.inFlight })
                        return (detail+previews).sumOf { it.bytes } + memory.inFlight + memory.thumbnails
                    }
                    combined(large,attaching)
                    var peak = 0L
                    repeat(8) { n ->
                        val a = pdf.request(if (n%2==0) views else views.reversed(),1509,1132,upper,true) {
                            PlannedPage("id$it",50+it,595f,842f)
                        }
                        val b = pdf.request(dock,1509,460,lower,true)
                        assertTrue(a.visible.any { !it.preview })
                        assertTrue(b.visible.any { !it.preview })
                        peak = maxOf(peak,combined(a,b))
                    }
                    peak
                }
                println("MULTI heap=$heap joint=${bytes.sum()} perDocument=$bytes limit=${2*memory.limit}")
                assertTrue(bytes.sum()<=2*memory.limit && 2*memory.limit<=(heap.toLong() shl 19))
            } finally { pair.forEach { it.close() } }
        }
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
            val overlap = previous.intersect(replacement.toSet())
            assertTrue(overlap.isNotEmpty() && overlap.size<previous.size)
            assertTrue(previous.all { (tiles.peek(it)!=null) == (it in overlap) })
            tiles.load(previous) {}
            assertTrue(previous.all { tiles.drawable(it) != null })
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
