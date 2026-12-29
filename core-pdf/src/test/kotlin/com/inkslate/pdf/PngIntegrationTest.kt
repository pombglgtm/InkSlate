package com.inkslate.pdf

import android.graphics.BitmapFactory
import android.graphics.Color
import com.inkslate.canvas.*
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PngIntegrationTest {
    @Test fun singleAndStripContainLatestInkOnCorrectPages() = runBlocking {
        val samples = File("../build/reports/m2/samples", System.getProperty("inkslate.samples") ?: "local")
            .apply { mkdirs() }
        val first = PlannedPage("red", null, 800f, 200f)
        val second = PlannedPage("blue", null, 400f, 200f, PageTemplate.GRID)
        for (pages in listOf(listOf(second), listOf(first, second))) {
            val output = File(samples, "note-${pages.size}.png")
            val recorded = mutableListOf<Int>()
            PngExport.write(null, DocumentPagePlan(pages), output, { page ->
                val color = if (page.pageId == "red") Color.RED else Color.BLUE
                val stroke = StrokeElement("dot", BrushType.BALLPOINT, color, 24f, 1f,
                    listOf(StrokePoint(page.width/2, page.height/2, 1f, 0f, 0f, 1)), 0)
                PageScene(page.pageId, page.width, page.height, listOf(stroke))
            }) { recorded.add(it) }
            val image = BitmapFactory.decodeFile(output.absolutePath)
            val width = if (pages.size == 1) 3072 else 2048
            assertEquals(width, image.width)
            assertEquals(1536, image.height)
            assertEquals((1..pages.size).toList(), recorded)
            assertEquals(Color.BLUE, image.getPixel(width / 2, image.height - width / 4))
            if (pages.size == 2) assertEquals(Color.RED, image.getPixel(width / 2, 256))
            assertEquals(0xfffffefa.toInt(), image.getPixel(10, 10))
            image.recycle()
        }
    }
}
