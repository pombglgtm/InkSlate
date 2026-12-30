package com.inkslate.notes

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.inkslate.canvas.*
import com.inkslate.pdf.*
import com.tom_roush.pdfbox.pdmodel.*
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33],application=InkApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ResizeVeilTest {
    private val pane = DocumentPaneSession("doc", PageScene("page",100f,100f))
    private val frame = Frame(listOf(Sheet(pane,ViewportTransform(),100f,100f,
        PageTemplate.GRID,null,false)),false,1)
    private val veil = ResizeVeil(RuntimeEnvironment.getApplication()).apply { layout(0,0,200,140) }

    private fun rendered() = Bitmap.createBitmap(200,140,Bitmap.Config.ARGB_8888).also { veil.draw(Canvas(it)) }

    @Test fun retiredAndroidXListenerIgnoresAnAlreadyCopiedSizeDispatchAndCompletesRedraw() {
        val view = SurfaceView(RuntimeEnvironment.getApplication())
        val holder = view.holder
        val callbacks = shadowOf(view).fakeSurfaceHolder.callbacks
        val before = callbacks.toSet()
        val registration = RendererHolder(holder)
        var sizes = 0
        var redraws = 0
        var completed = 0
        registration.addCallback(object : SurfaceHolder.Callback2 {
            override fun surfaceCreated(h: SurfaceHolder) = Unit
            override fun surfaceChanged(h: SurfaceHolder,f: Int,w: Int,height: Int) { sizes++ }
            override fun surfaceDestroyed(h: SurfaceHolder) { fail("late destroy") }
            override fun surfaceRedrawNeeded(h: SurfaceHolder) { redraws++ }
            override fun surfaceRedrawNeededAsync(h: SurfaceHolder,finished: Runnable) {
                redraws++
                finished.run()
            }
        })
        val copied = (callbacks - before).single() as SurfaceHolder.Callback2
        copied.surfaceChanged(holder,1,800,900)
        copied.surfaceRedrawNeeded(holder)
        copied.surfaceRedrawNeededAsync(holder) { completed++ }
        assertEquals(2,redraws)
        assertEquals(1,completed)
        registration.retire()
        assertEquals(before,callbacks.toSet())
        copied.surfaceChanged(holder,1,700,900)
        copied.surfaceDestroyed(holder)
        copied.surfaceRedrawNeeded(holder)
        copied.surfaceRedrawNeededAsync(holder) { completed++ }
        assertEquals(1,sizes)
        assertEquals(2,redraws)
        assertEquals(2,completed)
    }

    @Test fun replacingAWindowFenceDrainsItsReleaseAndRejectsTheCopiedCallback() {
        val screen = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val view = ResizeVeil(screen.get())
            screen.get().setContentView(view)
            shadowOf(Looper.getMainLooper()).idleFor(40,TimeUnit.MILLISECONDS)
            view.cover(frame,100,100,1,1)
            val info = ReflectionHelpers.getField<Any>(view,"mAttachInfo")
            val original = view.isHardwareAccelerated
            val releases = mutableListOf<Int>()
            fun capture(i: Int): Runnable {
                view.afterWindowFrame { releases += i }
                return ReflectionHelpers.callInstanceMethod<List<Runnable>>(
                    view.viewTreeObserver,"captureFrameCommitCallbacks").single()
            }
            try {
                ReflectionHelpers.setField(info,"mHardwareAccelerated",true)
                val first = capture(1)
                assertTrue(releases.isEmpty())
                val next = capture(2)
                assertEquals(listOf(1),releases)
                first.run()
                assertEquals(listOf(1),releases)
                next.run()
                view.clear()
                first.run()
                next.run()
                assertEquals(listOf(1,2),releases)
            } finally {
                ReflectionHelpers.setField(info,"mHardwareAccelerated",original)
            }
        } finally { screen.pause().stop().destroy() }
    }

    @Test fun capturedCoverCommitReleasesOnceEvenAfterTimeoutOrDetach() {
        val looper = shadowOf(Looper.getMainLooper())
        for (delivery in listOf("commit","timeout","detach")) {
            val screen = Robolectric.buildActivity(Activity::class.java).setup()
            try {
                val view = ResizeVeil(screen.get())
                screen.get().setContentView(view)
                looper.idleFor(40,TimeUnit.MILLISECONDS)
                assertTrue(view.isAttachedToWindow)
                val start = SystemClock.uptimeMillis()
                view.cover(frame,100,100,1,1)
                assertNotNull(view.snapshot)
                var releases = 0
                // API 33 Robolectric has no hardware window. Capture the real observer callback
                // like ViewRootImpl, restoring the flag before any window traversal.
                val info = ReflectionHelpers.getField<Any>(view,"mAttachInfo")
                val original = view.isHardwareAccelerated
                val captured = try {
                    ReflectionHelpers.setField(info,"mHardwareAccelerated",true)
                    view.afterWindowFrame { releases++ }
                    assertEquals(0,releases)
                    ReflectionHelpers.callInstanceMethod<List<Runnable>>(
                        view.viewTreeObserver,"captureFrameCommitCallbacks").single()
                } finally {
                    ReflectionHelpers.setField(info,"mHardwareAccelerated",original)
                }
                when (delivery) {
                    "commit" -> {
                        captured.run()
                        assertEquals(1,releases)
                        assertTrue(view.isShown)
                        view.presented(2,2)
                    }
                    "timeout" -> {
                        // Native drawing can itself advance the simulated clock.
                        val elapsed = SystemClock.uptimeMillis()-start
                        looper.idleFor(899-elapsed,TimeUnit.MILLISECONDS)
                        assertTrue(view.isShown)
                        assertEquals(0,releases)
                        looper.idleFor(1,TimeUnit.MILLISECONDS)
                    }
                    "detach" -> screen.get().setContentView(View(screen.get()))
                }
                assertEquals(1,releases)
                assertEquals(View.INVISIBLE,view.visibility)
                assertNull(view.snapshot)
                repeat(2) { captured.run() }
                looper.idleFor(1100,TimeUnit.MILLISECONDS)
                assertEquals(1,releases)
            } finally {
                screen.pause().stop().destroy()
            }
        }
    }

    @Test fun snapshotIsCenteredWithoutStretchingAndSurvivesStaleTickets() {
        pane.tools = PenBox(preset=Preset(BrushType.BALLPOINT,Color.RED,8f))
        val input = InkGesture(pane,Tool.INK,Vec2(20f,50f),1f,1f)
        for (x in listOf(20f,80f)) input.append(StrokePoint(x,50f,1f,0f,0f,x.toLong()))
        assertTrue(input.finish())
        veil.cover(frame,100,100,5,18)
        val snapshot = checkNotNull(veil.snapshot)
        pane.undo()
        val bitmap = rendered()
        assertEquals(Color.RED,bitmap.getPixel(100,70))
        assertEquals(0xffe4eaed.toInt(),bitmap.getPixel(49,70))
        assertEquals(0xffe4eaed.toInt(),bitmap.getPixel(150,70))
        assertEquals(0xfffffefa.toInt(),bitmap.getPixel(51,70))
        assertNotEquals(bitmap.getPixel(81,40),bitmap.getPixel(79,40))
        veil.presented(5,19)
        veil.presented(6,18)
        assertSame(snapshot,veil.snapshot)
        veil.presented(6,19)
        assertNull(veil.snapshot)
        assertEquals(View.INVISIBLE,veil.visibility)
        assertFalse(snapshot.isRecycled)
    }

    @Test @Config(shadows=[SoftwarePdf::class,SoftwarePage::class])
    fun snapshotReadsPreviouslyLoadedPreviewAndPatchesWithoutDiscardingCachedImages() = runBlocking {
        val source = RuntimeEnvironment.getApplication().cacheDir.resolve("veil.pdf")
        PDDocument().use { pdf ->
            val page = PDPage(PDRectangle(100f,100f))
            pdf.addPage(page)
            PDPageContentStream(pdf,page).use {
                it.setNonStrokingColor(1f,0f,0f)
                it.addRect(10f,10f,80f,80f)
                it.fill()
            }
            pdf.save(source)
        }
        PdfTiles(source,PdfMemory(256,512L shl 20)).use { pdf ->
            val keys = pdf.plan(listOf(PdfViewport(0,100f,100f,ViewportTransform())),100,100)
            val preview = keys.filter { it.preview }
            assertTrue(preview.isNotEmpty() && keys.size > preview.size)
            val sheet = frame.sheets.single().copy(pdf=pdf,keys=keys)
            for (plan in listOf(preview,keys)) {
                pdf.load(plan) {}
                val before = plan.associateWith { checkNotNull(pdf.peek(it)) }
                veil.cover(frame.copy(sheets=listOf(sheet)),100,100,1,1)
                assertEquals(Color.RED,rendered().getPixel(100,70))
                veil.clear()
                for ((key,image) in before) {
                    assertSame(image,pdf.peek(key))
                    assertFalse(image.isRecycled)
                }
            }
        }
    }

    @Test fun outOfMemoryMissingFrameAndOversizeStayOpaqueWithoutRecycling() {
        veil.cover(frame,100,100,0,0) { _,_ -> throw OutOfMemoryError("synthetic") }
        assertNull(veil.snapshot)
        assertEquals(View.VISIBLE,veil.visibility)
        assertEquals(0xffe4eaed.toInt(),rendered().getPixel(100,70))
        veil.clear()
        for (f in listOf(frame.copy(sheets=emptyList(),dark=true),frame.copy(dark=true))) {
            val size = if (f.sheets.isEmpty()) 100 else Int.MAX_VALUE
            veil.cover(f,size,size,1,1) { _,_ -> throw AssertionError("must not allocate") }
            assertNull(veil.snapshot)
            assertEquals(View.VISIBLE,veil.visibility)
            assertEquals(0xff10151b.toInt(),rendered().getPixel(10,10))
            veil.clear()
        }
    }
}
