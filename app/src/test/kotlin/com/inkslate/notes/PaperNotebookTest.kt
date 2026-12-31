package com.inkslate.notes

import android.graphics.*
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.inkslate.canvas.*
import com.inkslate.storage.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33],application=InkApplication::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PaperNotebookTest {
    private val app get() = RuntimeEnvironment.getApplication() as InkApplication
    private val store = ViewModelStore()
    private val model by lazy {
        ViewModelProvider(store,ViewModelProvider.AndroidViewModelFactory(app))[NotebookModel::class.java]
    }

    private fun await(condition: () -> Boolean) {
        val limit = System.nanoTime()+TimeUnit.SECONDS.toNanos(12)
        while (!condition()) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.nanoTime()>limit) fail("Timeout: ${model.notice}")
            Thread.yield()
        }
    }

    @After fun close() {
        store.clear()
        app.library.close()
    }

    @Test fun pagePlanPreservesEachPaperWithoutChangingSourceIndicesOrIdentity() {
        val originals = listOf(
            PageEntity("source","book",0,595f,842f,"BLANK",42),
            PageEntity("inset","book",1,595f,842f,"BLANK",null,"paper-1.png",BackgroundMode.FIT),
            PageEntity("cover","book",2,595f,842f,"BLANK",null,"paper-2.png",BackgroundMode.FILL)
        )
        assertEquals(originals,originals.plan().pages.mapIndexed { i,it -> it.entity("book",i) })
        val moved = originals.plan().move(2,0)
        assertEquals(1,moved.logicalIndex(42))
        assertEquals(listOf(originals[2],originals[0],originals[1]).mapIndexed { i,p -> p.copy(pageIndex=i) },
            moved.pages.mapIndexed { i,it -> it.entity("book",i) })
    }

    private fun addTemplate(color: Int): String {
        val image = Bitmap.createBitmap(120,80,Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        val bytes = ByteArrayOutputStream().use {
            assertTrue(image.compress(Bitmap.CompressFormat.PNG,100,it))
            it.toByteArray()
        }
        return runBlocking { app.templates.import { bytes.inputStream() }.name }
    }

    private fun done() {
        await { !model.busy && model.active != null }
        assertNull(model.notice)
        assertEquals(model.pages,runBlocking { model.catalog.pages(model.book!!.id) })
    }

    @Test fun rejectedCreateRemovesOnlyItsOwnCopyAndKeepsTemplateAndOtherNotebooks() {
        val cover = addTemplate(Color.CYAN)
        model.create("保留",PaperSize.A4,600f,800f,PageTemplate.BLANK,background=cover)
        done()
        val original = model.book!!
        val root = app.filesDir.resolve("documents")
        val old = root.walkTopDown().map { it.relativeTo(root).path }.toSet()
        model.folder = "removed-parent"
        model.create("拒绝",PaperSize.A4,600f,800f,PageTemplate.BLANK,background=cover)
        await { !model.busy }
        assertNotNull(model.notice)
        assertEquals(original,runBlocking { model.catalog.allDocs().single() })
        assertEquals(old,root.walkTopDown().map { it.relativeTo(root).path }.toSet())
        assertEquals(Color.CYAN,runBlocking { app.templates.preview(cover) }.getPixel(0,0))
        assertEquals(Color.CYAN,model.rich!!.assets.read(original.defaultBackgroundAsset!!).getPixel(0,0))
    }

    @Test fun documentCopiesSurviveTemplateDeletionReopenAddInsertReorderAndRemoval() {
        val cover = addTemplate(Color.CYAN)
        model.create("自定义底图",PaperSize.A4,600f,800f,PageTemplate.DOTTED,
            background=cover,mode=BackgroundMode.FIT)
        done()
        val doc = model.book!!
        val first = model.pages.single()
        assertTrue(doc.createdAt > 0 && doc.updatedAt == doc.createdAt)
        val name = first.backgroundAssetName!!
        assertNotEquals(cover,name)
        assertEquals("BLANK",first.template)
        assertEquals(name,doc.defaultBackgroundAsset)
        assertEquals(BackgroundMode.FIT,doc.defaultBackgroundMode)
        assertEquals(BackgroundMode.FIT,first.backgroundMode)
        runBlocking { app.templates.delete(cover) }
        assertEquals(Color.CYAN,model.rich!!.assets.read(name).getPixel(0,0))
        model.addPage()
        done()
        val other = model.pages.last()
        assertEquals(first.copy(id=other.id,pageIndex=1),other)
        val local = addTemplate(Color.YELLOW)
        model.customPaper(other.id,local,BackgroundMode.FILL,PaperScope.PAGE)
        done()
        val edited = model.pages[1]
        assertEquals(Color.YELLOW,model.rich!!.assets.read(edited.backgroundAssetName!!).getPixel(0,0))
        assertEquals(name,model.book!!.defaultBackgroundAsset)
        assertEquals(first,model.pages[0])
        model.insertPage(0,PageTemplate.GRID,0)
        done()
        assertNull(model.pages.first().backgroundAssetName)
        assertEquals("GRID",model.pages.first().template)
        model.movePage(2,0)
        done()
        model.deletePage(1)
        done()
        assertEquals(listOf(edited.copy(pageIndex=0),first.copy(pageIndex=1)),model.pages)
        model.leave()
        await { !model.busy }
        model.open(runBlocking { model.catalog.document(doc.id) }!!)
        done()
        model.addPage()
        done()
        assertEquals(name,model.pages.last().backgroundAssetName)
        assertEquals(BackgroundMode.FIT,model.pages.last().backgroundMode)
        val changed = runBlocking { model.catalog.document(doc.id) }!!
        assertTrue(changed.updatedAt > doc.updatedAt)
        assertEquals(doc.createdAt,changed.createdAt)
    }

    @Test fun paperScopeAndTimestampGuardsExcludeStaleBusyInfiniteAndOriginalPages() {
        val name = addTemplate(Color.BLUE)
        model.create("guard",PaperSize.A4,600f,800f,PageTemplate.BLANK)
        done()
        model.addPage()
        done()
        val first = model.pages.first()
        val last = model.pages.last()
        val id = first.documentId
        fun current() = runBlocking { model.catalog.document(id)!! }
        val original = current()
        model.customPaper(first.id,name,BackgroundMode.FILL,PaperScope.ALL)
        done()
        model.busy = true
        model.customPaper(last.id,name,BackgroundMode.FILL,PaperScope.ALL)
        model.busy = false
        done()
        assertEquals(original,current())
        assertFalse(app.filesDir.resolve("documents/$id/assets").exists())
        model.customPaper(last.id,name,BackgroundMode.FIT,PaperScope.PAGE_AND_DEFAULT)
        done()
        val withDefault = current()
        assertTrue(withDefault.updatedAt > original.updatedAt)
        assertEquals(first,model.pages.first())
        assertNotNull(withDefault.defaultBackgroundAsset)
        assertEquals(BackgroundMode.FIT,withDefault.defaultBackgroundMode)
        model.addPage()
        done()
        assertEquals(model.pages[1].backgroundAssetName,model.pages[2].backgroundAssetName)
        model.customPaper(model.pages.last().id,name,BackgroundMode.FILL,PaperScope.ALL)
        done()
        assertTrue(model.pages.all { it.backgroundAssetName == withDefault.defaultBackgroundAsset &&
            it.backgroundMode == BackgroundMode.FILL })
        assertTrue(current().updatedAt > withDefault.updatedAt)
        val applied = current()
        model.template(PageTemplate.GRID,PaperScope.PAGE_AND_DEFAULT)
        done()
        assertNull(current().defaultBackgroundAsset)
        assertEquals("GRID",current().defaultTemplate)
        assertNull(model.pages.last().backgroundAssetName)
        assertEquals(withDefault.defaultBackgroundAsset,model.pages.first().backgroundAssetName)
        assertTrue(current().updatedAt > applied.updatedAt)
        model.addPage()
        done()
        assertEquals("GRID",model.pages.last().template)
        model.leave()
        await { !model.busy }
        model.create("Board",PaperSize.A4,600f,800f,PageTemplate.BLANK,infinite=true)
        done()
        model.customPaper(model.pages.first().id,name,BackgroundMode.FIT,PaperScope.ALL)
        done()
        assertNull(model.pages.single().backgroundAssetName)
        val pdf = original.copy(id="pdf",type=PDF_DOCUMENT,paperSize="PDF")
        val source = first.copy(id="pdf-0",documentId=pdf.id,sourcePdfPageIndex=0)
        val insert = source.copy(id="insert",sourcePdfPageIndex=null,pageIndex=1)
        runBlocking {
            model.catalog.importPdf(pdf,listOf(source))
            model.catalog.insertPage(insert)
            assertTrue(runCatching {
                model.catalog.setPaper(source.id,"BLANK","bg.png",BackgroundMode.FIT,PaperScope.ALL)
            }.isFailure)
            model.catalog.setPaper(insert.id,"BLANK","bg.png",BackgroundMode.FIT,PaperScope.ALL)
            val updated = model.catalog.pages(pdf.id)
            assertEquals(source,updated[0])
            assertEquals("bg.png",updated[1].backgroundAssetName)
        }
    }

    @Test fun liveWindowAndResizeSnapshotSharePlacementAndNeverTintTheBitmapOrExports() {
        val color = 0xff90dace.toInt()
        val name = addTemplate(color)
        model.create("Paper",PaperSize.A4,600f,800f,PageTemplate.BLANK,background=name)
        done()
        val row = model.pages.single()
        val asset = row.backgroundAssetName!!
        val sceneImage = model.rich!!.images
        val pane = model.active!!
        pane.add(StrokeElement("ink",BrushType.BALLPOINT,Color.RED,16f,1f,
            listOf(StrokePoint(120f,400f,1f,0f,0f,1),StrokePoint(480f,400f,1f,0f,0f,2)),1))
        val samples = File("../build/reports/polish-w3/samples/screen").apply { mkdirs() }
        fun Bitmap.save(filename: String) = samples.resolve(filename).outputStream().use {
            assertTrue(compress(Bitmap.CompressFormat.PNG,100,it))
        }
        InkViewHarness(model,nativeWindow=true).use { h ->
            h.current.present()
            h.advance()
            await { sceneImage.get(asset) != null }
            val original = sceneImage.get(asset)!!
            for (mode in BackgroundMode.entries) {
                model.customPaper(row.id,name,mode,PaperScope.PAGE)
                done()
                for (dark in listOf(false,true)) {
                    model.dark = dark
                    h.view.update(model.revision,dark)
                    repeat(2) { h.current.present(); h.advance() }
                    val renderer = h.current.painter
                    val frame = renderer.frame
                    val sheet = frame.sheets.single()
                    assertEquals(dark,frame.dark)
                    val image = Bitmap.createBitmap(800,1080,Bitmap.Config.ARGB_8888)
                    renderer.drawScene(Canvas(image),800,1080,frame)
                    val suffix = "$mode-${if (dark) "night" else "day"}.png"
                    image.save("view-$suffix")
                    val veil = h.view.veil
                    val available = snapshotTestHeadroom(800,1080)
                    veil.cover(frame,800,1080,0,0)
                    println("PAPER mode=$mode dark=$dark available=$available captured=${veil.snapshot!=null}")
                    val snapshot = checkNotNull(veil.snapshot) { "$suffix missing snapshot, available=$available" }
                    snapshot.save("veil-$suffix")
                    assertTrue(image.sameAs(snapshot))
                    fun pixel(y: Float): Int {
                        val center = sheet.transform.screen(Vec2(300f,y))
                        return image.getPixel(center.x.toInt(),center.y.toInt())
                    }
                    if (dark) assertTrue(Color.green(pixel(300f)) in 100 until Color.green(color))
                    else {
                        assertEquals(color,pixel(300f))
                        assertEquals(Color.RED,pixel(400f))
                    }
                    val margin = if (dark) 0xff22282f.toInt() else 0xfffffefa.toInt()
                    assertEquals(if (mode == BackgroundMode.FILL) pixel(300f) else margin,pixel(80f))
                    assertEquals(color,original.getPixel(0,0))
                    assertFalse(original.isRecycled)
                    if (dark && mode==BackgroundMode.FILL) {
                        model.customPaper(row.id,name,BackgroundMode.FIT,PaperScope.PAGE)
                        done()
                        h.view.update(model.revision,dark)
                        assertNull("The previous layout cannot remain in the resize cover",veil.snapshot)
                    }
                    veil.clear()
                }
                val thumb = runBlocking { model.thumbnailFor(model.pages.single()) }
                assertEquals(color,thumb.getPixel(thumb.width/2,thumb.height*3/8))
            }
            val file = samples.resolve("export-from-night.png")
            runBlocking { generateExport(file,Output.PAGE,null,model.pages.plan(),{ pane.scene },model.rich!!.assets) {} }
            val exported = BitmapFactory.decodeFile(file.path)
            assertEquals(color,exported.getPixel(exported.width/2,exported.height*3/8))
        }
    }

    @Test fun firstPageIdentityPaperAndSavedPixelsDriveOnlyTheAffectedCover() {
        model.create("Cover",PaperSize.A4,600f,800f,PageTemplate.BLANK)
        done()
        val id = model.book!!.id
        val file = app.cacheDir.resolve("shelf-v4/$id.png")
        fun cover(): Bitmap = runBlocking { withTimeout(8_000) { app.covers.images(id).filterNotNull().first() } }
        fun invalidated() {
            assertNull(app.covers.cached(id))
            assertFalse(file.exists())
        }
        fun draw(color: Int) {
            model.edit { add(StrokeElement("mark-$color",BrushType.BALLPOINT,color,36f,1f,
                listOf(StrokePoint(100f,400f,1f,0f,0f,1),StrokePoint(500f,400f,1f,0f,0f,2)),1)) }
            assertTrue(runBlocking { model.pendingSave().await() }.canNavigate)
        }
        val before = runBlocking { model.catalog.document(id) }
        val blank = cover()
        assertEquals(before,runBlocking { model.catalog.document(id) })
        assertTrue(file.length()>0)
        model.addPage()
        done()
        draw(Color.MAGENTA)
        model.template(PageTemplate.DOTTED)
        done()
        model.rename(id,"Revised",false)
        done()
        assertSame(blank,cover())
        model.movePage(1,0)
        done()
        invalidated()
        val annotated = cover()
        assertEquals(Color.MAGENTA,annotated.getPixel(annotated.width/2,annotated.height/2))
        model.template(PageTemplate.GRID)
        done()
        invalidated()
        val grid = cover()
        assertFalse(grid.sameAs(annotated))
        val template = addTemplate(Color.CYAN)
        val idOne = model.pages.first().id
        model.customPaper(idOne,template,BackgroundMode.FIT,PaperScope.PAGE)
        done()
        invalidated()
        val fit = cover()
        assertEquals(Color.CYAN,fit.getPixel(10,120))
        assertNotEquals(Color.CYAN,fit.getPixel(10,10))
        model.customPaper(idOne,template,BackgroundMode.FILL,PaperScope.PAGE)
        done()
        invalidated()
        val fill = cover()
        assertEquals(Color.CYAN,fill.getPixel(10,10))
        model.customPaper(idOne,template,BackgroundMode.FILL,PaperScope.PAGE_AND_DEFAULT)
        done()
        assertSame(fill,cover())
        model.insertPage(0,PageTemplate.BLANK,0)
        done()
        invalidated()
        assertTrue(blank.sameAs(cover()))
        model.deletePage(0)
        done()
        invalidated()
        assertTrue(fill.sameAs(cover()))
        draw(Color.BLUE)
        invalidated()
        val blue = cover()
        assertEquals(Color.BLUE,blue.getPixel(blue.width/2,blue.height/2))
        model.leave()
        await { !model.busy }
        model.remove(id,false)
        await { !model.busy }
        assertSame(blue,cover())
        model.purge(id,false)
        await { !model.busy }
        invalidated()
        assertNull(runBlocking { model.catalog.document(id) })
        assertFalse(blue.isRecycled)
    }
}
