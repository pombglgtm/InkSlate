package com.inkslate.notes

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import com.inkslate.canvas.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class InkRenderingTest {
    private val tr = ViewportTransform(12f, Vec2(-480f, -600f))
    private val pane = DocumentPaneSession("d", PageScene("p", 600f, 800f))
    private val sheet = Sheet(pane, tr, 600f, 800f, PageTemplate.BLANK, null, false)

    private class FailingCanvas : Canvas(Bitmap.createBitmap(480, 640, Bitmap.Config.ARGB_8888)) {
        var paths = 0
        override fun drawPath(path: Path, paint: Paint) {
            if (++paths == 1) throw IllegalStateException("injected draw failure")
            super.drawPath(path, paint)
        }
    }

    private fun ink(): InkGesture {
        pane.tools = PenBox(preset = Preset(BrushType.HIGHLIGHTER, 0xffeeb538.toInt(), 10f))
        return InkGesture(pane, Tool.INK, Vec2(50f, 60f), 1f, 12f,
            writing=WritingOptions(highlighterStraighten=false)).apply {
            append(StrokePoint(50f, 60f, .6f, 0f, 0f, 20L))
            append(StrokePoint(64f, 76f, .7f, 0f, 0f, 40L))
        }
    }

    @Test fun failedZoomedHighlightDoesNotUnwindTheRendererOrPolluteTheNextFrame() {
        val failures = mutableListOf<String>()
        val renderer = InkRenderer(failed = { where, _ -> failures.add(where) })
        val canvas = FailingCanvas()
        val depth = canvas.saveCount
        assertTrue(ink().finish())
        renderer.frame = Frame(listOf(sheet), false, 1)
        renderer.onDrawMultiBufferedLayer(canvas, 480, 640, emptyList())
        assertEquals(depth, canvas.saveCount)
        renderer.onDrawMultiBufferedLayer(canvas, 480, 640, emptyList())
        assertEquals(2, canvas.paths)
        assertEquals(listOf("scene"), failures)
        assertEquals(depth, canvas.saveCount)
    }

    @Test fun failedFrontStrokeCanStillCommitRealSamples() {
        val failures = mutableListOf<String>()
        val renderer = InkRenderer(failed = { where, _ -> failures.add(where) })
        val canvas = FailingCanvas()
        val depth = canvas.saveCount
        val gesture = ink()
        renderer.front.begin(1)
        renderer.onDrawFrontBufferedLayer(canvas, 480, 640,
            Segment(1, tr, 600f, 800f, gesture.preview(null), false))
        assertEquals(depth, canvas.saveCount)
        renderer.front.end()
        assertTrue(gesture.finish())
        renderer.frame = Frame(listOf(sheet), false, 2)
        renderer.onDrawMultiBufferedLayer(canvas, 480, 640, emptyList())
        assertEquals(2, canvas.paths)
        assertEquals(listOf("front"), failures)
        assertEquals(1, pane.scene.elements.size)
    }
}
