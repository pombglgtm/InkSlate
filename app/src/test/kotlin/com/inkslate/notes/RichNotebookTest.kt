package com.inkslate.notes

import android.graphics.*
import android.net.Uri
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.inkslate.canvas.*
import com.inkslate.storage.*
import java.io.File
import java.io.ByteArrayOutputStream
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.cos.COSName
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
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
class RichNotebookTest {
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
    private fun create(board: Boolean = false) {
        model.create("Local",PaperSize.A4,600f,800f,PageTemplate.DOTTED,infinite=board)
        await { !model.busy && model.active != null }
    }
    @After fun close() {
        store.clear()
        app.library.close()
    }
    private fun search(query: String) = runBlocking { model.search(query) }

    @Test fun textChangesUseActualPageWriterAndClipboardStaysInsideDocument() {
        create()
        assertEquals(PAGED_NOTEBOOK,model.book!!.type)
        val book = model.book!!
        val pane = model.active!!
        model.beginText(pane,Vec2(120f,160f))
        val draft = model.rich!!.draft!!.element
        val entry = draft.copy(markdownText="- [ ] 待办 **中文**",fontSize=26f,colorArgb=0xff123456.toInt())
        model.saveText(entry)
        assertEquals(entry,pane.selectedBox())
        assertEquals(pane.pageId,search("中文").single().pageId)
        model.beginText(pane,entry.frame.center,entry)
        model.saveText(entry.copy(markdownText="替换后的条目"))
        assertTrue(search("中文").isEmpty())
        model.edit { undo() }
        assertTrue(search("替换").isEmpty())
        assertEquals(0,search("中文").single().textIndex)
        pane.selectOnly(entry.id)
        model.copySelection(cut=true)
        assertTrue(pane.scene.elements.isEmpty())
        assertTrue(search("中文").isEmpty())
        model.addPage()
        await { !model.busy && model.index==1 && model.active!=null }
        model.paste()
        val pasted = model.active!!.selectedBox() as TextElement
        assertNotEquals(entry.id,pasted.id)
        assertEquals(entry.markdownText,pasted.markdownText)
        assertEquals(model.active!!.pageId,search("中文").single().pageId)
        model.leave()
        await { model.book == null && !model.busy }
        model.open(book)
        await { model.active!=null && !model.busy }
        assertNull(model.rich!!.clipboard)
        val hit = search("中文").single()
        model.jump(hit)
        await { !model.busy && model.index==1 && model.active!=null }
        assertEquals(pasted,model.active!!.scene.elements.single())
        model.edit { selectOnly(pasted.id); deleteSelection() }
        assertTrue(search("中文").isEmpty())
        model.edit { undo() }
        assertEquals(hit,search("中文").single())
        model.deletePage()
        await { !model.busy && model.pages.size==1 }
        assertTrue(search("中文").isEmpty())
    }

    @Test fun hiddenTapeIsRemovedBeforeInfiniteExportBoundsForBothFormats() {
        create(true)
        val tape = TapeElement("far",Bounds(-81000f,-40000f,-80700f,-39960f),0xff75a9ec.toInt(),1,revealed=true)
        val page = model.active!!.scene
        val only = page.copy(elements=listOf(tape))
        val origin = page.copy(elements=listOf(ShapeElement("shape",Bounds(10f,10f,250f,140f),Color.BLACK,0)))
        val mixed = origin.copy(elements=origin.elements+tape)
        val dir = File("../build/reports/v1.1-wave-b/samples/board").apply { mkdirs() }
        for (kind in listOf(Output.VECTOR,Output.PAGE)) {
            fun export(name: String,scene: PageScene,keep: Boolean=false): File {
                val file = dir.resolve(name+kind.suffix)
                runBlocking { generateExport(file,kind,null,model.pages.plan(),{ scene },infinite=true,keepTape=keep) {} }
                return file
            }
            val error = runCatching { export("only-hidden",only) }.exceptionOrNull()
            assertTrue(error?.message?.contains("画布为空")==true)
            assertFalse(dir.resolve("only-hidden"+kind.suffix).exists())
            val kept = export("only-mask",only,true)
            val expected = export("origin",origin)
            val actual = export("far-hidden",mixed)
            if (kind == Output.PAGE) {
                assertArrayEquals(expected.readBytes(),actual.readBytes())
                val bitmap = BitmapFactory.decodeFile(kept.path)
                assertEquals(tape.colorArgb,bitmap.getPixel(bitmap.width/2,bitmap.height/2))
            } else PDDocument.load(expected).use { a -> PDDocument.load(actual).use { b ->
                val x = a.getPage(0)
                val y = b.getPage(0)
                assertEquals(x.mediaBox.width,y.mediaBox.width,0f)
                assertEquals(x.mediaBox.height,y.mediaBox.height,0f)
                assertArrayEquals(x.contents.use { it.readBytes() },y.contents.use { it.readBytes() })
                PDDocument.load(kept).use { assertTrue(it.getPage(0).contents.use { s -> s.readBytes().isNotEmpty() }) }
            } }
        }
    }

    @Test fun infiniteIsSingleAndEmptyContentNeverReachesPngOrPdf() {
        create(true)
        assertEquals(INFINITE_CANVAS,model.book!!.type)
        assertFalse(model.continuous)
        model.addPage()
        model.toggleLayout()
        assertEquals(1,model.pages.size)
        assertFalse(model.continuous)
        val sheet = model.pages.single()
        for (kind in listOf(Output.VECTOR,Output.PAGE)) {
            val stage = File(app.cacheDir,"empty"+kind.suffix)
            val problem = runCatching { runBlocking {
                generateExport(stage,kind,null,model.pages.plan(),{ model.active!!.scene },infinite=true) {}
            } }.exceptionOrNull()
            assertTrue(problem?.message?.contains("画布为空")==true)
            assertFalse(stage.exists())
        }
        val point = Vec2(-49900f,-49000f)
        model.beginText(model.active!!,point)
        model.saveText(model.rich!!.draft!!.element.copy(markdownText="负坐标"))
        assertEquals(sheet.id,search("负坐标").single().pageId)
        val item = model.active!!.scene.elements.single()
        assertTrue(item.bounds.l < -49000f)
        val stage = File(app.cacheDir,"board.png")
        runBlocking { generateExport(stage,Output.PAGE,null,model.pages.plan(),{ model.active!!.scene },infinite=true) {} }
        val bitmap = BitmapFactory.decodeFile(stage.path)
        assertEquals(3072,bitmap.width)
        assertTrue((0 until bitmap.height step 5).any { y ->
            (0 until bitmap.width step 5).any { x -> Color.red(bitmap.getPixel(x,y)) < 100 }
        })
    }

    @Test fun imageChooserRejectsStalePageAndOpensPrivateCopyAfterReopen() {
        create()
        val doc = model.book!!
        val id = model.active!!.pageId
        val source = app.cacheDir.resolve("generated.png")
        val bitmap = Bitmap.createBitmap(128,32,Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.CYAN)
        source.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) }
        model.insertImage(doc.id,"stale",Uri.fromFile(source))
        await { !model.busy }
        assertTrue(model.active!!.scene.elements.isEmpty())
        assertFalse(app.filesDir.resolve("documents/${doc.id}/assets").exists())
        model.insertImage(doc.id,id,Uri.fromFile(source))
        await { !model.busy }
        val item = model.active!!.selectedBox() as ImageElement
        assertEquals(4f,item.width/item.height,.00001f)
        assertTrue(item.assetName.endsWith(".png"))
        assertTrue(item.assetName != source.name)
        val view = model.rich!!.images
        val owner = Any()
        view.plan(owner,mapOf(item.assetName to 128))
        await { view.get(item.assetName)!=null }
        assertEquals(Color.CYAN,view.get(item.assetName)!!.getPixel(0,0))
        view.release(owner)
        model.leave()
        await { !model.busy && model.book == null }
        assertNull(view.get(item.assetName))
        source.writeText("changed original")
        model.open(doc)
        await { !model.busy && model.active!=null }
        assertEquals(item,model.active!!.scene.elements.single())
        val image = model.rich!!.assets.read(item.assetName)
        assertEquals(Color.CYAN,image.getPixel(0,0))
    }

    @Test fun mixedClipboardSurvivesReopenAndAllThreeDestinationsContainTheCurrentPrivateAsset() {
        create()
        val book = model.book!!
        val first = model.active!!
        val generated = app.cacheDir.resolve("blue.png")
        val bitmap = Bitmap.createBitmap(144,96,Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.BLUE)
        generated.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,it)) }
        model.insertImage(book.id,first.pageId,Uri.fromFile(generated))
        await { !model.busy }
        val image = first.selectedBox() as ImageElement
        val original = image.copy(frame=Bounds(210f,380f,354f,476f),cropRect=Bounds(.25f,.25f,.75f,.75f))
        first.updateElement(original)
        val caption = TextElement("caption",Bounds(120f,120f,500f,270f),Color.BLACK,1,
            "## 中文 lesson\n- [ ] 笔记",fontSize=24f)
        first.add(caption)
        first.add(ShapeGeometry(ShapeKind.ARROW,listOf(Vec2(160f,320f),Vec2(430f,320f)))
            .element("arrow",Preset(BrushType.DASHED,Color.RED,4f),1f,2))
        first.add(StrokeElement("ink",BrushType.BALLPOINT,Color.BLACK,6f,1f,
            listOf(StrokePoint(260f,240f,.5f,0f,0f,1)),3))
        first.lasso(Bounds(50f,50f,550f,520f).corners)
        assertEquals(4,first.selected.size)
        model.copySelection(cut=false)
        model.addPage()
        await { model.index==1 && model.active!=null && !model.busy }
        model.paste()
        val second = model.active!!
        assertEquals(4,second.selected.size)
        assertTrue(second.scene.elements.none { first.element(it.id)!=null })
        val secondPhoto = second.scene.images.single()
        assertEquals(image.assetName,secondPhoto.assetName)
        assertEquals(original.cropRect,secondPhoto.cropRect)
        model.leave()
        await { model.book==null && !model.busy }
        generated.writeText("synthetic source no longer readable")
        model.open(book)
        await { model.sessionAt(1)!=null && !model.busy }
        assertEquals(listOf(first.pageId,second.pageId),search("中文").map { it.pageId })
        model.jump(1)
        await { !model.busy && model.active?.pageId == second.pageId }
        val current = model.active!!
        assertEquals(second.scene,current.scene)
        val task = current.scene.elements.filterIsInstance<TextElement>().single()
        model.edit { updateElement(task.toggle(1)) }
        model.dark=true
        val dir = File("../build/reports/m3/samples",System.getProperty("inkslate.samples") ?: "local")
            .apply { mkdirs() }
        fun export(kind: Output): File {
            // The URI belongs only to Robolectric. Exercise NotebookModel and
            // ExportDelivery, replacing the external provider's stream alone.
            val uri = Uri.parse("content://test.inkslate/documents/${kind.name}")
            val sink = object : ByteArrayOutputStream() {
                var closed = false
                override fun close() { super.close(); closed = true }
            }
            shadowOf(app.contentResolver).registerOutputStream(uri,sink)
            model.export(ExportRequest(kind,book.id,current.pageId),uri)
            await { !model.busy }
            assertEquals("已导出 · ${kind.label}",model.notice)
            assertTrue(sink.closed && sink.size()>0)
            assertTrue(app.cacheDir.listFiles().orEmpty().none { it.name.startsWith("export-") })
            return File(dir,"delivered"+kind.suffix).also { it.writeBytes(sink.toByteArray()) }
        }
        PDDocument.load(export(Output.VECTOR)).use { doc ->
            assertEquals(2,doc.numberOfPages)
            for (page in doc.pages) {
                val commands = page.contentStreams.asSequence().last().toByteArray().decodeToString()
                assertTrue(commands.contains("W*") && commands.contains(" Do") && commands.contains(" d\n"))
                assertTrue(page.resources.propertiesNames.any {
                    page.resources.getProperties(it).cosObject.getString(COSName.ACTUAL_TEXT)?.contains("中文 lesson")==true
                })
                assertEquals(1,page.resources.xObjectNames.count())
            }
        }
        assertEquals(second.pageId,search("[x]").single().pageId)
        val single = BitmapFactory.decodeFile(export(Output.PAGE).path)
        val strip = BitmapFactory.decodeFile(export(Output.STRIP).path)
        fun verify(b: Bitmap,photo: ImageElement,top: Int,h: Int) {
            fun pixel(x: Float) = b.getPixel((x*b.width/book.width).toInt(),
                top+(photo.frame.center.y*h/book.height).toInt())
            assertEquals(Color.BLUE,pixel(photo.frame.center.x))
            assertEquals(0xfffffefa.toInt(),pixel(photo.frame.l+6f))
        }
        verify(single,secondPhoto,0,single.height)
        verify(strip,original,0,strip.height/2)
        verify(strip,secondPhoto,strip.height/2,strip.height/2)
        assertEquals(Color.BLACK,task.colorArgb)
        assertEquals(current.scene,runBlocking { app.store.read(book.id,second.pageId).scene })
    }
}
