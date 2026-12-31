package com.inkslate.notes

import android.graphics.*
import android.os.Looper
import android.view.MotionEvent.*
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.TimeUnit
import androidx.room.Room
import com.inkslate.canvas.*
import com.inkslate.pdf.*
import com.inkslate.storage.*
import com.tom_roush.pdfbox.pdmodel.*
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import java.io.*
import java.nio.file.Files
import java.util.zip.ZipFile
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33],application=InkApplication::class,shadows=[SoftwarePdf::class,SoftwarePage::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ArchiveRoundTripTest {
    private val app get() = RuntimeEnvironment.getApplication() as InkApplication
    private val sample = File("../build/reports/m4/samples",System.getProperty("inkslate.samples") ?: "local")
    private val note = DocumentEntity("note","sub","代数","A4",600f,800f,"GRID",PAGED_NOTEBOOK,true)
    private val page = PageEntity("p","note",0,600f,800f,"GRID")
    private val pdf = note.copy(id="pdf",type=PDF_DOCUMENT,paperSize="PDF",title="Lecture")
    private val pdfPage = page.copy(id="origin",documentId="pdf",sourcePdfPageIndex=0)
    private val region = Bounds(.05f,.05f,.65f,.25f)
    private val box = Bounds(20f,40f,340f,200f)
    private val dir = Files.createTempDirectory("ink-archive").toFile()

    private inner class Catalog : Closeable {
        val root = Files.createTempDirectory(dir.toPath(),"db").toFile()
        val library = Room.inMemoryDatabaseBuilder(app,Library::class.java).allowMainThreadQueries().build()
        val dao = library.dao()
        val store = PageFiles(AtomicPageFileStore(root),dao)
        val archive = LibraryBackup(root,library,store,::extractArchivePdf)
        override fun close() { library.close() }
        suspend fun restore(file: File) = file.inputStream().use { archive.restore(it,true) }
        fun file(name: String) = root.resolve("documents/$name")
        suspend fun fill() {
            dao.insertFolder(FolderEntity("parent",null,"课程"))
            dao.insertFolder(FolderEntity("sub","parent","第一章"))
            dao.create(note,page)
            dao.insertPage(page.copy(id="draft",pageIndex=1))
            dao.addTag(TagEntity("tag","书签"))
            dao.addTag(TagEntity("tag2","考点"))
            dao.assign(DocumentTagCrossRef("note","tag"))
            dao.assign(DocumentTagCrossRef("note","tag2"))
            dao.create(note.copy(id="trash",title="回收",trashedAt=12345),page.copy(id="hidden",documentId="trash"))
            val src = file("pdf/source.pdf")
            src.parentFile!!.mkdirs()
            PDDocument().use { d ->
                repeat(2) { i ->
                    val sheet = PDPage(PDRectangle(600f,800f))
                    d.addPage(sheet)
                    PDPageContentStream(d,sheet).use { out ->
                        out.beginText()
                        out.setFont(PDType1Font.HELVETICA,20f)
                        out.newLineAtOffset(50f,740f)
                        out.showText("Source Text $i")
                        out.endText()
                    }
                }
                d.save(src)
            }
            dao.importPdf(pdf,listOf(pdfPage,pdfPage.copy(id="removed",pageIndex=1,sourcePdfPageIndex=1)))
            val image = Bitmap.createBitmap(160,90,Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
            val assets = ImageAssets(root,"note")
            fun fix(name: String,to: String) { check(file("note/assets/$name").renameTo(file("note/assets/$to.png"))) }
            fix(assets.store(image).name,"photo")
            fix(assets.store(image).name,"orphan")
            val clip = capturePdf(src,0,region)
            assertTrue((0 until clip.width step 4).any { x -> (0 until clip.height step 4).any { y ->
                Color.red(clip.getPixel(x,y)) < 128
            } })
            fix(assets.store(clip).name,"excerpt")
            val card = ExcerptCardElement("card",box,-1,6,"link",assetName="excerpt.png",sourceTitle=pdf.title,
                sourceDocId="pdf",normalizedRect=region,createdAt=1234)
            val stroke = StrokeElement("s",BrushType.FOUNTAIN_PEN,Color.BLUE,3f,1f,
                listOf(StrokePoint(10f,20f,.6f,0f,0f,999),StrokePoint(70f,90f,.4f,0f,0f,1003)),0)
            store.save("note",PageScene("p",600f,800f,listOf(stroke,
                ShapeElement("shape",box,Color.RED,1),TextElement("text",box,Color.BLUE,2,"**复习，例题**"),
                ImageElement("pic",box,-1,3,"photo.png",cropRect=Bounds(.1f,.2f,.7f,.9f)),card,
                card.copy(id="lost",excerptId="lost",sourcePageIndex=1))))
            val pdfAsset = ImageAssets(root,"pdf").store(clip)
            store.save("pdf",PageScene("origin",600f,800f,listOf(stroke,
                card.copy(id="pdfcard",excerptId="self",assetName=pdfAsset.name))))
            dao.applyPlan("pdf",dao.pages("pdf"),listOf(pdfPage))
            dao.indexPage(pdfPage,"Source Text 0")
            assertNull(dao.link("lost"))
        }
    }

    // Both ZIPs are unmodified production exports from 1eca589, including PDF and cards.
    @Test fun waveTwoFullAndSingleArchivesWithoutNewMetadataRemainRestorable() = runBlocking {
        for ((name,type) in listOf("library" to BackupType.FULL_LIBRARY,"note" to BackupType.SINGLE_DOCUMENT)) {
            val file = dir.resolve("$name.zip")
            checkNotNull(javaClass.getResourceAsStream("/wave3/$name.zip")).use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
            val timestamp = ZipFile(file).use { zip ->
                val manifest = zip.getInputStream(zip.getEntry("manifest.json")).reader().readText()
                for (absent in listOf("createdAt","updatedAt","defaultBackgroundAsset","defaultBackgroundMode")) {
                    assertFalse(org.json.JSONObject(manifest).getJSONArray("documents").getJSONObject(0).has(absent))
                }
                assertFalse(manifest.contains("backgroundAssetName"))
                org.json.JSONObject(manifest).getLong("timestamp")
            }
            Catalog().use { restored ->
                assertEquals(type,restored.restore(file))
                val d = restored.dao
                val row = checkNotNull(d.document("note"))
                assertTrue(timestamp>0)
                assertEquals(note.copy(createdAt=timestamp,updatedAt=timestamp),row)
                assertEquals(page,d.pages(row.id).first())
                assertEquals("p",d.global("复习，").single().pageId)
                assertTrue(restored.file("note/assets/excerpt.png").isFile)
                assertEquals(2,restored.store.read("note","p").scene!!.cards.size)
                if (type==BackupType.FULL_LIBRARY) {
                    assertEquals("origin",d.global("Source Text 0").single().pageId)
                    assertEquals(2,d.links().size)
                    assertTrue(d.document("trash")!!.isTrashed)
                }
                val out=File("../build/reports/polish-w3/samples/archives").apply { mkdirs() }
                restored.archive.export(out.resolve("upgraded-$name.zip"),if (name=="note") row.id else null)
                println("LEGACY $name timestamp=$timestamp restored=${d.allDocs()} pages=${d.allPages()} links=${d.links()}")
            }
        }
    }

    @After fun cleanup() { dir.deleteRecursively() }

    @Test fun productionFullAndSingleRoundTripsWithAssetsLinksSearchAndOrphanRemoval() = runBlocking {
        sample.mkdirs()
        Catalog().use { original ->
            original.fill()
            val savedNote = checkNotNull(original.dao.document("note"))
            assertTrue(savedNote.createdAt > 0 && savedNote.updatedAt > savedNote.createdAt)
            assertEquals(note.copy(createdAt=savedNote.createdAt,updatedAt=savedNote.updatedAt),savedNote)
            val full = sample.resolve("library.zip")
            val single = sample.resolve("note.zip")
            original.archive.export(full)
            original.archive.export(single,"note")
            for (zip in listOf(full,single)) ZipFile(zip).use {
                assertNull(it.getEntry("documents/note/assets/orphan.png"))
                assertNotNull(it.getEntry("documents/note/assets/photo.png"))
                assertNotNull(it.getEntry("documents/note/assets/excerpt.png"))
                assertNotNull(it.getEntry("documents/note/pages/draft.bin"))
            }
            Catalog().use { restored ->
                assertEquals(BackupType.FULL_LIBRARY,restored.restore(full))
                val a = original.dao
                val b = restored.dao
                assertEquals(a.allFolders().toSet(),b.allFolders().toSet())
                assertEquals(a.allDocs().toSet(),b.allDocs().toSet())
                assertEquals(a.allPages(),b.allPages())
                assertEquals(a.allAssignments().toSet(),b.allAssignments().toSet())
                assertEquals(a.allTags().toSet(),b.allTags().toSet())
                assertEquals(a.links().toSet(),b.links().toSet())
                assertEquals(2,b.links().size)
                assertEquals(savedNote,b.document("note"))
                assertTrue(b.document("trash")!!.isTrashed)
                assertTrue(b.global("回收").isEmpty())
                assertEquals("origin",b.global("Source Text 0").single().pageId)
                assertEquals("p",b.global("复习，").single().pageId)
                assertEquals("标签",b.global("考点").single().kind)
                assertEquals("标题",b.global("代数").single().kind)
                ZipFile(full).use { zip ->
                    for (entry in zip.entries()) if (entry.name != "manifest.json") {
                        val bytes = zip.getInputStream(entry).use { it.readBytes() }
                        assertArrayEquals(bytes,restored.root.resolve(entry.name).readBytes())
                        if (entry.name.endsWith(".bin")) {
                            val scene = PageCodec.decode(bytes)
                            val row = b.allPages().single { it.id == scene.pageId }
                            val previous = original.store.read(row.documentId,row.id).scene
                            assertEquals(previous ?: PageScene(row.id,row.width,row.height),scene)
                        }
                    }
                }
                assertEquals(BackupType.SINGLE_DOCUMENT,restored.restore(single))
                val copy = b.allDocs().single { it.id !in setOf("pdf","note","trash") }
                assertEquals(savedNote.copy(id=copy.id),copy)
                val fresh = b.pages(copy.id).first()
                assertNotEquals("p",fresh.id)
                val cards = restored.store.read(copy.id,fresh.id).scene!!.cards
                assertTrue(cards.none { it.excerptId in setOf("link","lost") })
                assertEquals(cards.first().link(copy.id,fresh.id),b.link(cards.first().excerptId))
                assertNull(b.link(cards.last().excerptId))
                assertEquals("note",b.link("link")!!.targetDocId)
                assertEquals(2,b.global("复习，").size)
                assertEquals(2,b.allAssignments().count { it.documentId == copy.id })
                assertArrayEquals(original.file("note/pages/p.bin").readBytes(),restored.file("note/pages/p.bin").readBytes())
            }
            Catalog().use { isolated ->
                isolated.restore(single)
                assertEquals(listOf(savedNote),isolated.dao.allDocs())
                assertEquals("p",isolated.dao.pages("note").first().id)
                assertTrue(isolated.dao.links().isEmpty())
                assertEquals(2,isolated.store.read("note","p").scene!!.cards.size)
                assertTrue(isolated.file("note/assets/excerpt.png").isFile)
            }
        }
    }

    @GraphicsMode(GraphicsMode.Mode.LEGACY)
    @Test fun realDragSendsToOtherViewTapReopensReorderedSourceAndDeletedPageFallsBack() {
        val store = ViewModelStore()
        val model = ViewModelProvider(store,ViewModelProvider.AndroidViewModelFactory(app))[NotebookModel::class.java]
        val space = Workspace(model)
        fun await() {
            val limit = System.nanoTime()+TimeUnit.SECONDS.toNanos(15)
            while (model.busy || space.visible.any { it.busy || it.active == null }) {
                shadowOf(Looper.getMainLooper()).idle()
                if (System.nanoTime() > limit) fail("Timeout ${model.notice}")
                Thread.yield()
            }
        }
        try {
            val origin = pdf.copy(folderId=null)
            val target = note.copy(folderId=null)
            val source = app.filesDir.resolve("documents/pdf").also { it.mkdirs() }
            PDDocument().use { doc ->
                repeat(2) { doc.addPage(PDPage(PDRectangle(600f,800f))) }
                doc.save(source.resolve("source.pdf"))
            }
            val dao = app.library.dao()
            runBlocking {
                dao.create(target,page)
                dao.importPdf(origin,listOf(pdfPage,pdfPage.copy(id="next",pageIndex=1,sourcePdfPageIndex=1)))
            }
            model.open(origin)
            await()
            val reader = space.current!!
            model.action { space.show(target,true) }
            await()
            val writer = space.current!!
            InkViewHarness(reader,lifecycle=reader.life).use { view ->
                assertTrue("surface missing",view.history.isNotEmpty())
                assertTrue("missing pane "+reader.active!!.viewport,view.current.painter.frame.sheets.any { it.pane === reader.active })
                reader.rich!!.capturing = true
                view.event(100,ACTION_DOWN,true,120f to 160f)
                assertTrue("pen did not start",view.view.penDown)
                view.event(120,ACTION_MOVE,true,470f to 200f)
                view.event(140,ACTION_UP,true,480f to 260f)
                await()
            }
            assertEquals("capture " + model.message + " / " + reader.message + " / " + space.capture +
                " / tool " + reader.rich!!.capturing + " / active " + space.active,1,writer.active!!.scene.cards.size)
            val card = writer.active!!.scene.cards.single()
            assertEquals(card.link("note","p"),runBlocking { dao.link(card.excerptId) })
            assertTrue(app.filesDir.resolve("documents/note/assets/"+card.assetName).isFile)
            assertTrue(reader.active!!.scene.elements.isEmpty())
            reader.insertPage(0,PageTemplate.GRID)
            await()
            reader.movePage(1,2)
            await()
            assertEquals(2,reader.pages.plan().logicalIndex(0))
            assertNull(reader.pages.plan().logicalIndex(11))
            // The last-read interleaf must not override the explicit PDF destination.
            reader.jump(0)
            await()
            assertEquals(0,reader.index)
            assertNull(reader.pages[0].sourcePdfPageIndex)
            space.closeTab(reader.paneId)
            await()
            assertFalse(space.paired)
            writer.setTools(writer.active!!.tools.copy(tool=Tool.INK))
            InkViewHarness(writer,lifecycle=writer.life).use { h ->
                val pt = writer.active!!.viewport.screen(card.frame.center)
                h.event(900,ACTION_DOWN,true,pt.x to pt.y)
                h.event(920,ACTION_UP,true,pt.x to pt.y)
                await()
            }
            assertEquals(listOf(card),writer.active!!.scene.elements)
            assertEquals("pdf",space.tabs[space.left]?.book?.id)
            val reopened = space.current!!
            assertEquals(2,reopened.index)
            InkViewHarness(reopened,lifecycle=reopened.life).use { h ->
                h.advance(300)
                val pane = reopened.active!!
                val center = card.normalizedRect.center
                val screen = pane.viewport.screen(Vec2(center.x*600f,center.y*800f))
                assertTrue(screen.x in 0f..800f && screen.y in 0f..1080f)
                assertNull(reopened.rich!!.highlight)
                h.advance(2400)
                assertTrue(pane.scene.elements.isEmpty())
                assertFalse(pane.history.canUndo)
                assertNull(runBlocking { app.store.read("pdf","origin") }.scene)
            }
            writer.addPage()
            await()
            assertEquals(1,writer.index)
            model.action { space.openCard(dao.link(card.excerptId)!!,target) }
            await()
            assertSame(writer,space.current)
            assertEquals(card,writer.active!!.selectedBox())
            // One ordinary finger tap still follows the excerpt immediately.
            // It must not wait for, or arm, blank-page double-tap zoom.
            writer.setTools(writer.active!!.tools.copy(tool=Tool.INK))
            InkViewHarness(writer,lifecycle=writer.life).use { h ->
                val initial = writer.active!!.viewport
                val pt = initial.screen(card.frame.center)
                h.event(4000,ACTION_DOWN,false,pt.x to pt.y)
                h.event(4020,ACTION_UP,false,pt.x to pt.y)
                await()
                assertSame(reopened,space.current)
                assertEquals(2,reopened.index)
                h.advance(350)
                assertEquals(initial,writer.active!!.viewport)
                assertTrue(h.current.previews.isEmpty())
            }
            model.action { space.openCard(dao.link(card.excerptId)!!,target) }
            await()
            assertSame(writer,space.current)
            assertEquals(card,writer.active!!.selectedBox())
            reopened.deletePage()
            await()
            space.follow(writer,card)
            await()
            assertTrue(model.message.orEmpty().contains("已删除"))
            assertEquals(card,writer.active!!.scene.cards.single())
        } finally { store.clear(); app.library.close() }
    }

    @Test fun independentPageCardTagAndFolderCollisionsCannotOverwriteExistingContent() = runBlocking {
        Catalog().use { src ->
            src.fill()
            val zip = dir.resolve("single.zip")
            src.archive.export(zip,"note")
            Catalog().use { dst ->
                val d = dst.dao
                d.insertFolder(FolderEntity("sub",null,"existing"))
                d.addTag(TagEntity("tag","existing"))
                d.create(note.copy(id="other"),page.copy(documentId="other"))
                val old = PageScene("p",600f,800f,listOf(ExcerptCardElement("a",box,-1,0,"link")))
                dst.store.save("other",old)
                dst.restore(zip)
                assertEquals(old,dst.store.read("other","p").scene)
                val key = d.pages("note").first().id
                assertNotEquals("p",key)
                assertNotEquals("link",dst.store.read("note",key).scene!!.cards.first().excerptId)
                assertNotEquals("sub",d.document("note")!!.folderId)
                assertEquals("existing",d.allTags().single { it.id == "tag" }.title)
            }
        }
    }
}
