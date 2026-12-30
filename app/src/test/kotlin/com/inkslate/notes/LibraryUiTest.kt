package com.inkslate.notes

import android.app.Activity
import android.content.Intent
import android.graphics.*
import android.net.Uri
import android.view.KeyEvent
import android.view.ViewGroup
import androidx.compose.material3.Surface
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.core.view.descendants
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.inkslate.canvas.*
import com.inkslate.storage.*
import com.tom_roush.pdfbox.pdmodel.*
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33],application=InkApplication::class,qualifiers="w360dp-h740dp-mdpi")
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LibraryUiTest {
    private val app get() = RuntimeEnvironment.getApplication() as InkApplication
    private val store = ViewModelStore()
    private val model by lazy {
        ViewModelProvider(store,ViewModelProvider.AndroidViewModelFactory(app))[NotebookModel::class.java]
    }
    @After fun close() { store.clear(); app.library.close() }

    private fun ComposePanel.until(condition: () -> Boolean) {
        val limit = System.nanoTime()+TimeUnit.SECONDS.toNanos(12)
        while (!condition()) {
            idle()
            if (System.nanoTime()>limit) fail("Timed out: ${model.notice}")
            Thread.yield()
        }
        idle()
    }

    private fun ComposePanel.record(name: String): Bitmap {
        val bitmap = snapshot()
        val dir = File("../build/reports/polish-w3/samples/compose").apply { mkdirs() }
        dir.resolve("$name.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,it)) }
        return bitmap
    }

    private fun pattern(): File {
        val image = Bitmap.createBitmap(360,180,Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        canvas.drawColor(0xff86d6cc.toInt())
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = 0xff3769a1.toInt()
        canvas.drawCircle(180f,90f,72f,paint)
        paint.color = Color.WHITE
        paint.textSize = 54f
        canvas.drawText("03",146f,108f,paint)
        return app.cacheDir.resolve("paper.png").also { file ->
            file.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG,100,it)) }
        }
    }

    @Test fun missingSystemImagePickerLeavesPaperChooserUsable() {
        val os = shadowOf(app)
        os.checkActivities(true)
        try {
            ComposePanel { Surface { Shelf(model) } }.use { ui ->
                ui.click("新笔记")
                ui.click("自定义底图")
                ui.until { runCatching { ui.label("导入一张图片，就能在不同笔记里重复使用。") }.isSuccess }
                ui.click("导入图片")
                ui.label("未找到可用的图片选择器")
                ui.click("关闭底图库")
                ui.label("自定义底图")
                assertTrue(runBlocking { app.templates.names().isEmpty() })
            }
        } finally { os.checkActivities(false) }
    }

    @Test fun narrowNewNoteImportsSelectsAndDeletesTemplateWithoutAffectingNotebookPaper() {
        val source = pattern()
        ComposePanel { Surface { Shelf(model) } }.use { ui ->
            ui.click("新笔记")
            ui.edit { ui.find { SemanticsActions.SetText in it }[SemanticsActions.SetText].action!!(AnnotatedString("实验记录")) }
            ui.click("自定义底图")
            ui.click("导入图片")
            val activity = shadowOf(ui.activity)
            val intent = activity.nextStartedActivityForResult.intent
            assertEquals(Intent.ACTION_OPEN_DOCUMENT,intent.action)
            assertEquals(listOf("image/*"),intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.toList())
            activity.receiveResult(intent,Activity.RESULT_OK,Intent().setData(Uri.fromFile(source)))
            ui.until { runCatching { ui.label("底图预览") }.isSuccess }
            ui.click("居中留白")
            ui.record("new-paper-360")
            ui.click("选用底图")
            ui.label("新页沿用此底图")
            ui.record("new-note-360")
            ui.click("确定")
            ui.until { !model.busy && model.active != null }
            assertEquals("实验记录",model.book!!.title)
            assertEquals(BackgroundMode.FIT,model.book!!.defaultBackgroundMode)
            assertEquals(BackgroundMode.FIT,model.pages.single().backgroundMode)
        }
        val applied = model.pages.single().backgroundAssetName!!
        ComposePanel { MoreTools(model,model.book!!,{},{}) }.use { ui ->
            ui.click("更多")
            ui.click("纸张模板")
            ui.click("自定义底图")
            ui.until { runCatching { ui.label("底图 1") }.isSuccess }
            ui.click("底图 1")
            ui.click("适配填充")
            ui.click("本页及新页")
            ui.record("apply-paper-360")
            ui.click("应用底图")
            ui.until { !model.busy && model.book!!.defaultBackgroundMode==BackgroundMode.FILL }
            assertEquals(BackgroundMode.FILL,model.pages.single().backgroundMode)
            assertEquals(applied,model.book!!.defaultBackgroundAsset)
            ui.click("更多")
            ui.click("纸张模板")
            ui.click("自定义底图")
            ui.until { runCatching { ui.label("底图 1") }.isSuccess }
            ui.click("底图 1")
            ui.click("删除模板")
            ui.click("确认删除")
            ui.until { runBlocking { app.templates.names() }.isEmpty() }
            ui.label("导入图片")
            assertEquals(0xff86d6cc.toInt(),model.rich!!.assets.read(applied).getPixel(0,0))
            assertEquals(applied,model.pages.single().backgroundAssetName)
        }
    }

    private fun ComposePanel.bookTitles(): List<String> {
        val host = root.descendants.filterIsInstance<ViewRootForTest>().first()
        host.measureAndLayoutForTest()
        host.updateSemanticsForTest()
        fun titles(node: SemanticsNode): List<String> = node.config
            .getOrNull(SemanticsProperties.ContentDescription).orEmpty().filter { it.startsWith("管理 ") }
            .map { it.removePrefix("管理 ") } + node.children.flatMap(::titles)
        return titles(host.semanticsOwner.rootSemanticsNode)
    }

    @Test fun moveFromShelfFiltersAndFolderCardsKeepsTheOpenDocumentAndRejectsCycles() {
        val space = Workspace(model)
        val doc = DocumentEntity("move",null,"读书记录","A4",600f,800f,"GRID",favorite=true)
        val dao = model.catalog
        val stored = runBlocking {
            dao.insertFolder(FolderEntity("a",null,"课程"))
            dao.insertFolder(FolderEntity("b","a","数学"))
            dao.insertFolder(FolderEntity("c","b","微积分"))
            dao.insertFolder(FolderEntity("d",null,"归档"))
            dao.insertFolder(FolderEntity("trash",null,"旧课本",4L))
            dao.create(doc,PageEntity("first",doc.id,0,600f,800f,"GRID"))
            dao.addTag(TagEntity("tag","学习"))
            dao.assign(DocumentTagCrossRef(doc.id,"tag"))
            dao.document(doc.id)!!
        }
        ComposePanel { Surface { Shelf(model) } }.use { ui ->
            model.open(stored)
            ui.until { !model.busy && space.current?.active != null }
            val open = space.current!!
            space.shelf()
            ui.until { !model.busy && ui.bookTitles().contains(doc.title) && app.covers.cached(doc.id)!=null }
            val cover = app.covers.cached(doc.id)
            ui.click("管理 读书记录")
            ui.popup("重命名")
            ui.edit { ui.popup("移动到…")[SemanticsActions.OnClick].action!!() }
            ui.label("当前位置")
            assertTrue(runCatching { ui.label("旧课本") }.isFailure)
            ui.click("微积分")
            ui.recordV1("move-book-360")
            ui.click("移到这里")
            ui.until { !model.busy && !ui.bookTitles().contains(doc.title) }
            assertEquals(stored.copy(folderId="c"),runBlocking { dao.document(doc.id) })
            assertEquals("c",open.book!!.folderId)
            assertSame(cover,app.covers.cached(doc.id))
            ui.click("管理 课程")
            ui.edit { ui.popup("移动到…")[SemanticsActions.OnClick].action!!() }
            for (name in listOf("课程","数学","微积分","旧课本"))
                assertTrue(name,runCatching { ui.label(name) }.isFailure)
            ui.click("归档")
            ui.click("移到这里")
            ui.until { !model.busy && ui.bookTitles()==listOf("归档") }
            for ((view,destination) in listOf("收藏夹" to "归档","学习" to "我的书库（根目录）")) {
                ui.click("书库导航")
                ui.click(view)
                ui.until { doc.title in ui.bookTitles() }
                ui.click("管理 读书记录")
                ui.edit { ui.popup("移动到…")[SemanticsActions.OnClick].action!!() }
                ui.click(destination)
                ui.click("移到这里")
                ui.until { !model.busy }
                assertEquals(if(view=="收藏夹") "d" else null,open.book!!.folderId)
            }
            assertEquals(stored,runBlocking { dao.document(doc.id) })
            ui.click("书库导航")
            ui.click("回收站")
            ui.until { ui.bookTitles()==listOf("旧课本") }
            ui.click("管理 旧课本")
            ui.popup("恢复")
            assertTrue(runCatching { ui.popup("移动到…") }.isFailure)
        }
    }

    @Test fun shelfSortReordersVisibleBooksPersistsAndRecoversInvalidValues() {
        val prefs = app.getSharedPreferences("pens",0)
        val base = DocumentEntity("one",null,"Blue","A4",600f,800f,"BLANK",createdAt=10,updatedAt=80)
        val older = base.copy(id="two",title="A4",createdAt=20,updatedAt=60)
        val oldest = base.copy(id="three",title="Draft",createdAt=30,updatedAt=40)
        runBlocking {
            for (doc in listOf(base,older,oldest)) model.catalog.create(doc,
                PageEntity("p-"+doc.id,doc.id,0,600f,800f,"BLANK"))
        }
        assertEquals(ShelfOrder.MODIFIED,model.settings.shelfOrder)
        ComposePanel { Surface { Shelf(model) } }.use { ui ->
            ui.until { ui.bookTitles()==listOf("Blue","A4","Draft") }
            ui.click("书架排序 · 最近修改")
            ui.record("sort-360")
            ui.click("创建时间")
            ui.until { ui.bookTitles()==listOf("Draft","A4","Blue") }
            ui.click("书架排序 · 创建时间")
            ui.click("名称")
            ui.until { ui.bookTitles()==listOf("A4","Blue","Draft") }
            InkSettings(prefs).use { assertEquals(ShelfOrder.NAME,it.shelfOrder) }
            prefs.edit().putInt("shelfOrder",123).apply()
            ui.until { ui.bookTitles()==listOf("Blue","A4","Draft") }
            InkSettings(prefs).use { assertEquals(ShelfOrder.MODIFIED,it.shelfOrder) }
        }
    }

    @Test fun liveNarrowFolderRepaintsSameIdOnRestoreAndKeepsOrderAcrossTagsAndFavorites() {
        val dao = model.catalog
        val root = FolderEntity("labs",null,"实验课程")
        val label = TagEntity("tag","光学")
        val a = DocumentEntity("optics",root.id,"光学笔记","A4",600f,800f,"BLANK",
            favorite=true,createdAt=20,updatedAt=20)
        val b = a.copy(id="formula",title="公式手册",createdAt=10,updatedAt=10)
        val page = PageEntity("one",a.id,0,600f,800f,"BLANK")
        val archive = LibraryBackup(app.filesDir,app.library,app.store,::extractArchivePdf)
        val backup = app.cacheDir.resolve("replace.zip")
        fun scene(ink: Int) = PageScene(page.id,600f,800f,listOf(
            StrokeElement("sample",BrushType.BALLPOINT,ink,72f,1f,
                listOf(StrokePoint(80f,400f,1f,0f,0f,1),StrokePoint(520f,400f,1f,0f,0f,2)),1)))
        val original = runBlocking {
            dao.insertFolder(root)
            dao.addTag(label)
            dao.create(a,page)
            dao.create(b,page.copy(id="two",documentId=b.id,template="GRID"))
            for (book in listOf(a,b)) dao.assign(DocumentTagCrossRef(book.id,label.id))
            app.store.save(a.id,scene(Color.GREEN))
            val before = dao.document(a.id)!!
            archive.export(backup)
            app.store.save(a.id,scene(Color.RED))
            dao.updateDoc(before)
            before
        }
        fun Bitmap.hasInk(color: Int) = (0 until height step 3).any { y ->
            (0 until width step 3).any { x -> getPixel(x,y) == color }
        }
        model.folder = root.id
        ComposePanel { Surface { Shelf(model) } }.use { ui ->
            fun painted(ink:Int) = ui.bookTitles()==listOf(a.title,b.title) &&
                app.covers.cached(a.id)?.getPixel(96,128)==ink &&
                listOf(a,b).all { runCatching { ui.label("首页预览 · "+it.title) }.isSuccess }
            ui.until { painted(Color.RED) }
            assertTrue(ui.record("shelf-360-before").hasInk(Color.RED))
            runBlocking { backup.inputStream().use { archive.restore(it,true) } }
            assertEquals(original,runBlocking { dao.document(a.id) })
            ui.until { painted(Color.GREEN) }
            val restored = ui.record("shelf-360-restored")
            assertTrue(restored.hasInk(Color.GREEN))
            assertFalse(restored.hasInk(Color.RED))
            val host = ui.root.descendants.filterIsInstance<ViewRootForTest>().first()
            fun textNodes(node: SemanticsNode): List<SemanticsNode> =
                listOf(node)+node.children.flatMap(::textNodes)
            val renderedTitles = textNodes(host.semanticsOwner.unmergedRootSemanticsNode)
                .flatMap { node ->
                    val lines = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                    node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(lines)
                    lines
                }.filter { it.layoutInput.text.text in listOf(root.title,a.title,b.title) }
            assertEquals(3,renderedTitles.size)
            for (title in renderedTitles) {
                assertFalse(title.layoutInput.text.text,(0 until title.lineCount).any(title::isLineEllipsized))
            }
            ui.click("书架排序 · 最近修改")
            ui.click("名称")
            val titled = listOf(a.title,b.title).sorted()
            ui.until { ui.bookTitles()==titled }
            for (category in listOf("收藏夹",label.title)) {
                ui.click("书库导航")
                ui.click(category)
                ui.until { ui.bookTitles()==titled }
                ui.label("书架排序 · 名称")
            }
            ui.click("书架排序 · 名称")
            ui.click("创建时间")
            ui.until { ui.bookTitles()==listOf(a.title,b.title) }
        }
    }

    private suspend fun seedShelf() {
        val docs = model.catalog
        val page = PageEntity("origin","paper",0,600f,800f,"BLANK")
        val note = DocumentEntity("paper",null,"实验记录","A4",600f,800f,"BLANK",PAGED_NOTEBOOK)
        val line = StrokeElement("ink",BrushType.BALLPOINT,Color.RED,16f,1f,
            listOf(StrokePoint(80f,480f,1f,0f,0f,1),StrokePoint(520f,480f,1f,0f,0f,2)),2)
        val title = TextElement("title",Bounds(50f,48f,550f,218f),0xff22364d.toInt(),1,
            "# 光学实验\n- [x] 记录折射率",fontSize=34f)
        val sample = pattern()
        val name = app.templates.import { sample.inputStream() }.name
        val copied = app.templates.copyToDocument(name,"paper")
        docs.create(note.copy(defaultBackgroundAsset=copied,defaultBackgroundMode=BackgroundMode.FIT),
            page.copy(backgroundAssetName=copied,backgroundMode=BackgroundMode.FIT))
        app.store.save("paper",PageScene(page.id,600f,800f,listOf(title,line)))
        docs.create(note.copy(id="board",title="负坐标概览",type=INFINITE_CANVAS),
            page.copy(id="negative",documentId="board",template="GRID"))
        val box = ShapeElement("box",Bounds(-8060f,-9060f,-7460f,-8660f),Color.BLUE,0,lineWidth=8f)
        app.store.save("board",PageScene("negative",600f,800f,listOf(
            box,title.copy(frame=Bounds(-8010f,-9010f,-7500f,-8790f)))))
        docs.create(note.copy(id="empty",title="新画布",type=INFINITE_CANVAS),
            page.copy(id="zero",documentId="empty"))
        val pdf = note.copy(id="lecture",title="几何讲义",type=PDF_DOCUMENT,paperSize="PDF")
        val source = app.filesDir.resolve("documents/lecture").apply { mkdirs() }.resolve("source.pdf")
        PDDocument().use { d ->
            repeat(2) { index ->
                val sheet = PDPage(PDRectangle(600f,800f))
                d.addPage(sheet)
                PDPageContentStream(d,sheet).use { out ->
                    out.setNonStrokingColor(0.1f,if (index==0) 0.7f else 0.2f,0.4f)
                    out.addRect(0f,510f,600f,290f)
                    out.fill()
                    out.setNonStrokingColor(1f,1f,1f)
                    out.beginText()
                    out.setFont(PDType1Font.HELVETICA_BOLD,62f)
                    out.newLineAtOffset(50f,620f)
                    out.showText("Lecture 0${index+1}")
                    out.endText()
                }
            }
            d.save(source)
        }
        docs.importPdf(pdf,List(2) { i -> page.copy(documentId="lecture",id="pdf$i",pageIndex=i,sourcePdfPageIndex=i) })
        app.store.save("lecture",PageScene("pdf0",600f,800f,listOf(line)))
        docs.create(note.copy(id="rich",title="图文笔记",favorite=true),
            page.copy(id="mix",documentId="rich",template="RULED"))
        val photo = ImageAssets(app.filesDir,"rich").import { sample.inputStream() }
        app.store.save("rich",PageScene("mix",600f,800f,listOf(title,
            ImageElement("asset",Bounds(80f,200f,520f,420f),-1,0,photo.name),line)))
    }

    @Test @Config(qualifiers="w1040dp-h820dp-mdpi",shadows=[SoftwarePdf::class,SoftwarePage::class])
    fun shelfCardsShowRealPdfPageBoardExtentsTemplateTextImageAndStrokes() {
        runBlocking { seedShelf() }
        val before = runBlocking { model.catalog.allDocs().associateBy { it.id } }
        ComposePanel { Surface { Shelf(model) } }.use { ui ->
            ui.until {
                ui.bookTitles().size==before.size && before.values.all { doc ->
                    app.covers.cached(doc.id)!=null && runCatching { ui.label("首页预览 · "+doc.title) }.isSuccess
                }
            }
            ui.record("shelf-1040")
            ui.label("PDF · 2 页")
            ui.label("无限画布")
            ui.label("A4 · 1 页")
            fun image(id:String):Bitmap {
                val actual = app.covers.cached(id)!!
                val folder = File("../build/reports/polish-w3/samples/shelf").apply { mkdirs() }
                folder.resolve("card-$id.png").outputStream().use { assertTrue(actual.compress(Bitmap.CompressFormat.PNG,100,it)) }
                return actual
            }
            val lecture = image("lecture")
            assertTrue(Color.green(lecture.getPixel(10,30))>150)
            assertEquals(Color.RED,lecture.getPixel(96,154))
            val paper = image("paper")
            assertEquals(0xff86d6cc.toInt(),paper.getPixel(10,125))
            assertEquals(0xfffffefa.toInt(),paper.getPixel(10,18))
            assertEquals(Color.RED,paper.getPixel(96,154))
            val rich = image("rich")
            assertEquals(0xff86d6cc.toInt(),rich.getPixel(34,100))
            assertTrue((10 until 60).any { y -> (12 until 170).any { x -> Color.red(rich.getPixel(x,y))<100 } })
            val board = image("board")
            assertTrue(board.width>board.height)
            assertTrue((0..16).any { x -> Color.red(board.getPixel(x,70))<100 })
            val empty = image("empty")
            assertNotEquals(empty.getPixel(5,5),empty.getPixel(10,10))
            assertEquals(before,runBlocking { model.catalog.allDocs().associateBy { it.id } })
        }
    }

    @Test fun settingsTapSwitchAndGuideUseEveryKeyFromTheActualDispatcher() {
        val prefs = app.getSharedPreferences("pens",0)
        assertTrue(model.settings.tapHistory)
        ComposePanel { SettingsAction(model.settings) }.use { ui ->
            ui.click("设置")
            ui.click("双指轻点撤销 / 三指轻点重做")
            assertFalse(model.settings.tapHistory)
            InkSettings(prefs).use { assertFalse(it.tapHistory) }
            ui.record("settings-360")
            ui.click("手势与快捷键说明")
            ui.label("撤销与重做")
            ui.label("缩放与平移")
            ui.label("编辑文本")
            ui.label("旋转选区")
            ui.record("touch-360")
            ui.click("手写笔")
            for (name in listOf("侧键模式","短按切换","长按临时使用","一笔成形")) ui.label(name)
            ui.record("stylus-360")
            ui.click("外接键盘")
            ui.record("keyboard-360")
            val view = ShadowDialog.getLatestDialog().window!!.decorView as ViewGroup
            val host = view.descendants.filterIsInstance<ViewRootForTest>().first()
            host.measureAndLayoutForTest()
            host.updateSemanticsForTest()
            fun texts(n: SemanticsNode): List<String> = n.config.getOrNull(SemanticsProperties.Text)
                .orEmpty().map { it.text } + n.children.flatMap(::texts)
            val visible = texts(host.semanticsOwner.rootSemanticsNode)
            val reference = EditorShortcut.entries.flatMap { listOf(it.title,it.labels) }
            assertEquals(reference,visible.dropWhile { it!=reference.first() })
            val keys = mutableSetOf<KeyChord>()
            for (command in EditorShortcut.entries) {
                for (key in command.keys) {
                    assertTrue(keys.add(key))
                    val mods = (if (key.ctrl) KeyEvent.META_CTRL_ON else 0) or
                        (if (key.shift) KeyEvent.META_SHIFT_ON else 0)
                    val event = KeyEvent(0,10,KeyEvent.ACTION_DOWN,key.code,0,mods)
                    assertEquals(command,EditorShortcut.match(event))
                    assertNull(EditorShortcut.match(KeyEvent.changeAction(event,KeyEvent.ACTION_UP)))
                    assertNull(EditorShortcut.match(KeyEvent(0,10,KeyEvent.ACTION_DOWN,key.code,0,mods or KeyEvent.META_ALT_ON)))
                }
            }
            assertEquals(25,keys.size)
            assertEquals("Ctrl+Z",EditorShortcut.UNDO.labels)
            assertEquals("Ctrl+Y / Ctrl+Shift+Z",EditorShortcut.REDO.labels)
            assertEquals("1 / P",EditorShortcut.PEN.labels)
            assertEquals("Ctrl+\\",EditorShortcut.SPLIT.labels)
            assertEquals("F11 / Ctrl+Shift+F",EditorShortcut.FULLSCREEN.labels)
            ui.click("返回设置")
            ui.click("完成")
        }
        prefs.edit().putString("tapHistory","invalid").apply()
        InkSettings(prefs).use { assertTrue(it.tapHistory) }
    }
}
