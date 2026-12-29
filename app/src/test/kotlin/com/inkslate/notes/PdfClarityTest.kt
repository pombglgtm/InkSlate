package com.inkslate.notes

import com.inkslate.canvas.*
import com.inkslate.pdf.*
import java.io.File
import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

private val a4 = Vec2(595f, 842f)
private val resolution = File("../build/reports/m2/clarity").apply { mkdirs() }

internal data class PdfPlacement(val index: Int, val paper: Vec2, val tr: ViewportTransform) {
    fun crop(window: Vec2): Bounds {
        val first = tr.world(Vec2(0f, 0f))
        val last = tr.world(window)
        return Bounds(max(first.x, 0f), max(first.y, 0f), min(last.x, paper.x), min(last.y, paper.y))
    }
}

internal data class Reading(val window: Vec2, val mode: String, val zoom: Int, val pages: List<PdfPlacement>) {
    val id get() = listOf(window.x.toInt(), window.y.toInt(), mode, zoom).joinToString("-")
    val main get() = pages.first { it.index == 2 }
}

/** Real PageLayout with 12dp gutters at density 2. Only 'absolute' injects an unconstrained zoom. */
internal fun readings() = buildList {
    for (screen in listOf(Vec2(2560f, 1600f), Vec2(2800f, 1800f))) {
        val gap = 24f
        val sizes = List(5) { a4 }
        val strip = PageStrip(sizes)
        fun capture(window: Vec2, mode: String, zoom: Int, layout: PageLayout, tr: ViewportTransform,
                    papers: List<Vec2> = sizes, continuous: Boolean = true) {
            val visible = (if (continuous) 0..4 else 2..2).mapNotNull { index ->
                val local = layout.relative(2, index, tr)
                val end = local.screen(papers[index])
                if (local.offset.x >= window.x || local.offset.y >= window.y || end.x <= 0 || end.y <= 0)
                    null else PdfPlacement(index, papers[index], local)
            }
            add(Reading(window, mode, zoom, visible))
        }
        val continuous = PageLayout(screen, a4, gap, true, 4, strip)
        val single = PageLayout(screen, a4, gap, false, 4, strip)
        for (zoom in listOf(1, 2, 4, 8, 12)) {
            fun scale(layout: PageLayout) = layout.navigate(2, layout.fit(2), screen * .5f,
                Vec2(0f, 0f), zoom.toFloat()).second
            capture(screen, "whole", zoom, single, scale(single), continuous = false)
            val fit = scale(continuous)
            capture(screen, "width", zoom, continuous, fit)
            val y = screen.y * .35f + .375f
            val (anchor, crossing) = continuous.navigate(2, fit, screen * .5f,
                Vec2(-.375f, y - fit.offset.y), 1f)
            check(anchor == 2)
            capture(screen, "seam", zoom, continuous, crossing)
            val center = (screen - a4 * zoom.toFloat()) * .5f + Vec2(.375f, -.625f)
            capture(screen, "absolute", zoom, continuous, ViewportTransform(zoom.toFloat(), center))
        }
        // Pan from an A4 landscape page at its real minimum into the adjacent portrait page.
        val mixed = sizes.toMutableList().also { it[1] = Vec2(842f, 595f) }
        val layout = PageLayout(screen, mixed[1], gap, true, 4, PageStrip(mixed))
        val start = layout.navigate(1, layout.fit(1), screen * .5f, Vec2(0f, 0f), .55f).second
        val target = (screen.y - a4.y * start.scale) * .5f
        val (index, middle) = layout.navigate(1, start, screen * .5f,
            Vec2(0f, target - layout.relative(1, 2, start).offset.y), 1f)
        check(index == 2)
        capture(screen, "mixed", 1, layout, middle, mixed)
        val portrait = Vec2(screen.y, screen.x)
        val upright = PageLayout(portrait, a4, gap, true, 4, strip)
        capture(portrait, "portrait", 1, upright, upright.fit(2))
    }
}

class PdfClarityTest {
    private val tablet = PdfMemory(512, 512L shl 20)
    private fun PdfPlacement.viewport() = PdfViewport(index, paper.x, paper.y, tr)
    private fun Reading.plan(memory: PdfMemory, quality: PdfQuality) = memory.plan(
        pages.sortedBy { abs(it.index - 2) }.map { it.viewport() }, window.x.toInt(), window.y.toInt(), quality)

    private fun checkBudget(keys: List<PdfRasterKey>, memory: PdfMemory) {
        assertTrue(keys.sumOf { if (it.preview) it.bytes else 0L } <= memory.previews)
        assertTrue(keys.sumOf { if (it.preview) 0L else it.bytes } <= memory.detail)
        assertTrue(keys.all { it.bytes <= memory.inFlight && it.width in 1..2048 && it.height in 1..2048 })
        assertTrue(2*(memory.previews + memory.detail + memory.thumbnails) + memory.inFlight <= memory.limit)
    }

    private fun covered(area: Pixels, patches: List<PdfPatch>) {
        var total = 0L
        for ((i, patch) in patches.withIndex()) {
            val r = patch.clip
            assertTrue(r.left >= area.left && r.top >= area.top && r.right <= area.right && r.bottom <= area.bottom)
            for (prior in patches.take(i)) {
                val b = prior.clip
                assertTrue(r.right <= b.left || b.right <= r.left || r.bottom <= b.top || b.bottom <= r.top)
            }
            total += r.width.toLong() * r.height
        }
        assertEquals(area.width.toLong() * area.height, total)
    }

    @Test fun everyVisibleCropGetsItsRequestedDensityAndCoversEachPixelOnce() {
        val pages = mutableListOf("id,visible,page,w,h,scale,offsetX,offsetY,leftPt,topPt,rightPt,bottomPt,quality,previewW,previewH,patches,left,top,right,bottom,ratioX,ratioY,bytes,totalDetails,totalPreview")
        val tiles = mutableListOf("id,page,quality,left,top,right,bottom,drawL,drawT,drawR,drawB,bmpW,bmpH,sx,sy,dx,dy")
        val cases = readings()
        assertEquals(44, cases.size)
        for (reading in cases) for (quality in PdfQuality.entries) {
            if (reading.mode in listOf("mixed", "portrait")) assertEquals(3, reading.pages.size)
            if (reading.mode == "seam") assertEquals(2, reading.pages.size)
            val keys = reading.plan(tablet, quality)
            checkBudget(keys, tablet)
            assertEquals(2, keys.first { !it.preview }.page)
            val window = reading.window
            for (p in reading.pages) {
                val tr = p.tr
                val crop = p.crop(window)
                val end = tr.screen(p.paper)
                val bounds = Pixels(max(0, floor(tr.offset.x).toInt()), max(0, floor(tr.offset.y).toInt()),
                    min(window.x.toInt(),ceil(end.x).toInt()), min(window.y.toInt(), ceil(end.y).toInt()))
                val own = keys.filter { it.page == p.index }
                val preview = own.single { it.preview }
                assertEquals(2048, max(preview.width,preview.height))
                val blocks = own.filterIsInstance<PdfPatch>()
                assertTrue(reading.id, blocks.isNotEmpty())
                covered(bounds, blocks)
                val ratioX = blocks.minOf { it.width.toDouble() / it.destination.width }
                val ratioY = blocks.minOf { it.height.toDouble() / it.destination.height }
                val expected = when (quality) {
                    PdfQuality.STANDARD -> 1.0
                    PdfQuality.HIGH -> 1.5
                    PdfQuality.ULTRA -> 2.0
                }
                assertEquals(expected, ratioX, 0.0)
                assertEquals(expected, ratioY, 0.0)
                for (b in blocks) {
                    val m = b.projection(p.paper.x.toInt(), p.paper.y.toInt())
                    assertEquals(expected, (m.sx / tr.scale).toDouble(), .000001)
                    assertEquals(expected, (m.sy / tr.scale).toDouble(), .000001)
                    val c = b.clip
                    val d = b.destination
                    tiles += listOf(reading.id,p.index,quality,c.left,c.top,c.right,c.bottom,d.left,d.top,d.right,
                        d.bottom,b.width,b.height,m.sx,m.sy,m.dx,m.dy).joinToString(",")
                }
                pages += listOf(reading.id,reading.pages.size,p.index,p.paper.x,p.paper.y,tr.scale,tr.offset.x,tr.offset.y,
                    crop.l,crop.t,crop.r,crop.b,quality,preview.width,preview.height,blocks.size,bounds.left,bounds.top,
                    bounds.right,bounds.bottom,ratioX,ratioY,blocks.sumOf { it.bytes },
                    keys.filterNot { it.preview }.sumOf { it.bytes },keys.filter { it.preview }.sumOf { it.bytes }).joinToString(",")
            }
        }
        File(resolution, "new.csv").writeText(pages.joinToString("\n"))
        File(resolution, "patches.csv").writeText(tiles.joinToString("\n"))
    }

    @Test fun fractionalCropOddEdgesAndPansRegisterWithInkAtEveryZoom() {
        val paper = Vec2(595.63f,842.875f)
        var worst = 0f
        for (zoom in listOf(1f,2f,4f,8f,12f)) for (quality in PdfQuality.entries) {
            val tr = ViewportTransform(zoom, Vec2(-30.375f*zoom,-52.625f*zoom))
            val page = PdfViewport(0,paper.x,paper.y,tr)
            val keys = tablet.plan(listOf(page), 1401, 919, quality)
            val patches = keys.filterIsInstance<PdfPatch>()
            assertTrue(patches.isNotEmpty())
            for (b in patches) {
                val m = b.projection(595,842)
                val r = b.destination
                // Feed the integer Android page coordinates through both projection and blit.
                for (point in listOf(Vec2(0f,0f),Vec2(140.375f,89.89f),paper)) {
                    val x = point.x * 595 / paper.x
                    val y = point.y * 842 / paper.y
                    val onScreen = Vec2((x*m.sx+m.dx)*r.width/b.width+r.left,
                        (y*m.sy+m.dy)*r.height/b.height+r.top)
                    val ink = tr.screen(point)
                    worst = max(worst, max(abs(onScreen.x-ink.x),abs(onScreen.y-ink.y)))
                }
            }
        }
        assertTrue("registration error $worst px", worst < .004f)
        File(resolution, "registration.txt").writeText("maxAxisErrorPx=$worst\n")
    }

    @Test fun boundedFallbackKeepsThePrimaryPageAheadOfNeighbours() {
        val table = mutableListOf("memoryClassMb,limit,previewCap,detailCap,inFlight,thumbCap,mainPreviewH,mainDensity,usedDetails")
        val reading = readings().single { it.id == "2800-1800-width-2" }
        for (heap in listOf(512,384,256,128,64,32,16)) {
            val memory = PdfMemory(heap, Long.MAX_VALUE)
            val keys = reading.plan(memory,PdfQuality.ULTRA)
            checkBudget(keys,memory)
            val density = keys.filterIsInstance<PdfPatch>().firstOrNull()?.let { it.width.toDouble()/it.destination.width }
            if (heap >= 512) assertEquals(2.0, density)
            if (heap == 256) assertEquals(1.5, density)
            if (heap == 128) assertEquals(1.0, density)
            if (heap <= 64) assertNull(density)
            table += listOf(heap,memory.limit,memory.previews,memory.detail,memory.inFlight,memory.thumbnails,
                keys.first().height,density ?: "coarse",keys.filterNot { it.preview }.sumOf { it.bytes }).joinToString(",")
            // Real seam geometry, now close enough to the limit for only the primary to get 2x.
            val seam = readings().single { it.id == "2800-1800-seam-2" }
            val primary = seam.copy(pages = listOf(seam.main)).plan(memory,PdfQuality.ULTRA)
            val withNeighbour = seam.plan(memory,PdfQuality.ULTRA)
            checkBudget(withNeighbour,memory)
            assertEquals(primary.filterIsInstance<PdfPatch>(),withNeighbour.filterIsInstance<PdfPatch>().filter { it.page == 2 })
        }
        assertEquals(PdfMemory(64, Long.MAX_VALUE).limit, PdfMemory(512,64L shl 20).limit)
        File(resolution,"budgets.csv").writeText(table.joinToString("\n"))
    }

    @Test fun enormousVirtualPagesTinyHeapsAndOffscreenInputsStayBounded() {
        val bottom = PdfViewport(3,100000f,99999f,ViewportTransform(12f,Vec2(-1197400f,-1198400f)))
        val narrow = PdfViewport(4,1f,100000f,ViewportTransform(12f))
        for (memory in listOf(tablet, PdfMemory(16,Long.MAX_VALUE), PdfMemory(0,0))) {
            for (view in listOf(bottom,narrow,bottom.copy(transform = ViewportTransform(12f)))) {
                val keys = memory.plan(listOf(view),Int.MAX_VALUE,Int.MAX_VALUE,PdfQuality.ULTRA)
                checkBudget(keys,memory)
                assertTrue(keys.size <= 65)
                assertTrue(keys.all { it is PdfTileKey && max(it.fullHeight,it.fullWidth) <= 32768 })
            }
        }
        val outside = bottom.copy(transform = ViewportTransform(1f, Vec2(Float.MAX_VALUE,0f)))
        assertTrue(tablet.plan(listOf(outside),400,600,PdfQuality.HIGH).isEmpty())
        assertTrue(tablet.plan(listOf(bottom),0,600,PdfQuality.HIGH).isEmpty())
    }
}
