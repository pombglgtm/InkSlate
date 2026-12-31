package com.inkslate.notes

import android.graphics.Bitmap
import android.net.Uri
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.inkslate.canvas.*
import com.inkslate.storage.*
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33],application=InkApplication::class,shadows=[SoftwarePdf::class,SoftwarePage::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
internal abstract class StudyFixture {
    protected val app get() = RuntimeEnvironment.getApplication() as InkApplication
    private val store = ViewModelStore()
    protected val home by lazy { ViewModelProvider(store,ViewModelProvider.AndroidViewModelFactory(app))[NotebookModel::class.java] }
    protected val space by lazy { Workspace(home) }
    protected val dao get() = app.library.dao()

    protected fun await(condition: () -> Boolean) {
        val limit = System.nanoTime()+TimeUnit.SECONDS.toNanos(12)
        while (!condition()) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.nanoTime()>limit && !condition()) fail(
                "timeout busy=${home.busy} progress=${home.progress} notice=${home.notice} " +
                    "views=${space.visible.map { it.busy to it.active?.pageId }}")
            Thread.yield()
        }
    }

    protected fun settled() = await { !home.busy && space.visible.all { !it.busy && it.active != null } }

    protected fun openPdf(widths: List<Int> = listOf(600,720,560,660)): NotebookModel {
        shadowOf(app.getSystemService(android.app.ActivityManager::class.java)!!).setMemoryClass(256)
        // The first native Paint can unpack Robolectric's renderer on Windows.
        // Resolve it outside the time limit for asynchronous document loading.
        android.graphics.Paint()
        space.resize(.5f)
        val source = File(app.cacheDir,"边栏练习.pdf")
        PDDocument().use { pdf ->
            widths.forEach { width ->
                val page = PDPage(PDRectangle(width.toFloat(),800f))
                pdf.addPage(page)
                PDPageContentStream(pdf,page).use { stream ->
                    stream.setNonStrokingColor(.15f,.39f,.62f)
                    stream.addRect(72f,540f,310f,14f)
                    stream.fill()
                    stream.setNonStrokingColor(.33f,.7f,.58f)
                    repeat(6) { i ->
                        stream.addRect(104+50f*i,397f,34f,20f+16*i)
                        stream.fill()
                    }
                }
            }
            pdf.save(source)
        }
        home.importPdf(Uri.fromFile(source))
        settled()
        assertEquals(home.message,widths.size,space.current?.pages?.size)
        return checkNotNull(space.current)
    }

    protected fun duplicate(left: NotebookModel): NotebookModel {
        home.action { space.show(left.book!!,split=true) }
        settled()
        assertSame(left,space.visible.first())
        return space.visible[1]
    }

    protected fun capture(pdf: NotebookModel,rect: Bounds,note: NotebookModel? = null): ExcerptLinkEntity {
        val page = pdf.pages[pdf.index]
        space.captured(pdf,page,rect)
        if (note == null) {
            val request = checkNotNull(space.capture)
            space.capture = null
            space.createNote(request)
        } else assertNull(space.capture) // The visible notebook is the automatic destination.
        settled()
        val target = note ?: space.visible.last()
        val item = target.active!!.scene.cards.last()
        val link = runBlocking { dao.link(item.excerptId) }!!
        await { pdf.document!!.excerpts[page.sourcePdfPageIndex]?.any { it.link==link }==true }
        return link
    }

    protected fun Bitmap.proof(name: String) {
        val samples = File("../build/reports/v1.2.0-rc1/samples").apply { mkdirs() }
        val out = File(samples,"$name.png")
        out.parentFile!!.mkdirs()
        assertTrue(width>0 && height>0)
        val colors = mutableSetOf<Int>()
        for (x in 0 until width step 5) for (y in 0 until height step 5) colors.add(getPixel(x,y))
        assertTrue("$name is blank",colors.size>2 && colors.any { it ushr 24==255 })
        out.outputStream().use { check(compress(Bitmap.CompressFormat.PNG,100,it)) }
    }

    @After fun close() {
        store.clear()
        app.library.close()
    }
}
