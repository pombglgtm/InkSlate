package com.inkslate.notes

import android.graphics.*
import android.os.Looper
import android.view.MotionEvent.*
import android.view.SurfaceView
import android.view.View
import androidx.core.view.children
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.inkslate.canvas.*
import com.inkslate.pdf.*
import com.tom_roush.pdfbox.pdmodel.*
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.*
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33],application=InkApplication::class,
    shadows=[SoftwarePdf::class,SoftwarePage::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class StudyInkTest {
    private val app get() = RuntimeEnvironment.getApplication() as InkApplication
    private val store = ViewModelStore()
    private val model by lazy {
        ViewModelProvider(store,ViewModelProvider.AndroidViewModelFactory(app))[NotebookModel::class.java]
    }
    private val pane get() = model.active!!
    private val dir = File("../build/reports/polish-w2/samples/app").apply { mkdirs() }
    private fun Bitmap.save(name: String) {
        dir.resolve("$name.png").outputStream().use { assertTrue(compress(Bitmap.CompressFormat.PNG,100,it)) }
    }
    private fun await(condition: () -> Boolean) {
        val limit = System.nanoTime()+TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.nanoTime()>limit) fail("timeout: "+model.notice)
            Thread.yield()
        }
    }

    private fun note(): InkViewHarness {
        model.create("Wave2",PaperSize.A4,600f,800f,PageTemplate.BLANK)
        await { !model.busy && model.active != null }
        return InkViewHarness(model,lifecycle=model.life,nativeWindow=true).apply { current.present(); advance() }
    }

    private fun InkViewHarness.show() {
        view.update(model.revision,model.dark)
        repeat(3) { advance(); current.present() }
        advance()
    }

    @After fun close() { store.clear(); app.library.close() }

    private fun line(id: String,y: Float,brush: BrushType,color: Int,width: Float,alpha: Float) =
        StrokeElement(id,brush,color,width,alpha,listOf(30f,280f).map { StrokePoint(it,y,.6f,0f,0f,0L) },4)

    @Test fun previewPatchesInkAndVeilUseOneDisplayTransformAndNeverRewriteTheirSources() = runBlocking {
        val source = dir.resolve("lecture.pdf")
        PDDocument().use { doc ->
            val page=PDPage(PDRectangle(320f,260f))
            doc.addPage(page)
            PDPageContentStream(doc,page).use { pen ->
                for ((i,c) in listOf(Color.RED,Color.GREEN,Color.BLUE,Color.BLACK).withIndex()) {
                    pen.setNonStrokingColor(Color.red(c)/255f,Color.green(c)/255f,Color.blue(c)/255f)
                    pen.addRect(30f+68*i,155f,50f,45f)
                    pen.fill()
                }
                pen.beginText()
                pen.setNonStrokingColor(0f,0f,0f)
                pen.setFont(PDType1Font.HELVETICA_BOLD,22f)
                pen.newLineAtOffset(30f,222f)
                pen.showText("RGB   |   Wave 2")
                pen.endText()
            }
            doc.save(source)
        }
        val raw=source.readBytes()
        val scene=PageScene("lecture",320f,260f,listOf(
            line("mark",137f,BrushType.HIGHLIGHTER,Color.YELLOW,24f,.38f),
            line("ink",160f,BrushType.BALLPOINT,Color.BLACK,5f,1f),
            TextElement("text",Bounds(30f,176f,286f,244f),Color.BLACK,2,"- [x] Review\n- [ ] Read",
                fontSize=22f,alignment=TextAlignment.CENTER,fill=NoteFill.MINT,border=true)))
        val tr=ViewportTransform(scale=2f)
        val pane=DocumentPaneSession("doc",scene)
        val renderer=InkRenderer()
        val veil=ResizeVeil(app).apply { layout(0,0,640,520) }
        val document=DocumentPagePlan(listOf(PlannedPage("lecture",0,320f,260f)))
        fun streams(file: File)=PDDocument.load(file).use { doc ->
            doc.getPage(0).contentStreams.asSequence().map { stream ->
                stream.cosObject.createRawInputStream().use { it.readBytes() }
            }.toList()
        }
        suspend fun export(label: String): Pair<ByteArray,List<ByteArray>> {
            val png=dir.resolve("lecture-$label.png")
            val vector=dir.resolve("lecture-$label.pdf")
            PngExport.write(source,document,png,{pane.scene})
            VectorExport.write(source,document,vector,{pane.scene})
            return png.readBytes() to streams(vector)
        }
        val before=export("before")
        val originalStream=streams(source).single()
        assertTrue(before.second.size>1 && before.second.any { it.contentEquals(originalStream) })
        PdfTiles(source,PdfMemory(256,512L shl 20)).use { pdf ->
            val keys=pdf.plan(listOf(PdfViewport(0,320f,260f,tr)),640,520)
            val preview=keys.filter { it.preview }
            assertTrue(preview.isNotEmpty() && keys.any { !it.preview })
            val thumbnail=pdf.thumbnail(0,160,130)
            val stamp=thumbnail.generationId
            for (plan in listOf(emptyList(),preview,keys)) {
                pdf.load(plan) {}
                if (plan.isEmpty()) assertSame(thumbnail,pdf.drawable(preview.single())?.second)
                val cached=plan.associateWith { key -> checkNotNull(pdf.peek(key)).let { it to it.generationId } }
                val sheet=Sheet(pane,tr,320f,260f,PageTemplate.BLANK,null,false,pdf,plan.ifEmpty { preview })
                val card=scene.elements.last() as TextElement
                val guide=GestureOverlay(app,{},{ fail("preview failed") }).apply {
                    layout(0,0,640,520)
                    show(pane,Segment(1,tr,320f,260f,Preview.Object(card,1,true),false))
                }
                for ((name,frame) in listOf("day" to Frame(listOf(sheet),false,1),
                    "smart" to Frame(listOf(sheet),true,1),"dim" to Frame(listOf(sheet),true,1,PdfNight.DIM))) {
                    val actual=Bitmap.createBitmap(640,520,Bitmap.Config.ARGB_8888)
                    renderer.drawScene(Canvas(actual),640,520,frame)
                    guide.updateColors(frame)
                    val previewCard=Bitmap.createBitmap(640,520,Bitmap.Config.ARGB_8888)
                    guide.draw(Canvas(previewCard))
                    assertEquals(actual.getPixel(80,400),previewCard.getPixel(80,400))
                    val available=snapshotTestHeadroom(640,520)
                    veil.cover(frame,640,520,1,1)
                    val raster=checkNotNull(veil.snapshot) { "$name keys=${plan.size} available=$available" }
                    assertTrue(actual.sameAs(raster))
                    veil.clear()
                    assertFalse(raster.isRecycled)
                    if (plan === keys) actual.save("lecture-$name")
                    if (name=="smart") {
                        assertEquals(NIGHT_PAPER,actual.getPixel(10,10))
                        assertEquals(226,Color.red(actual.getPixel(510,160)))
                        assertEquals(148,Color.red(actual.getPixel(140,320)))
                        val marker=actual.getPixel(140,274)
                        assertTrue(Color.red(marker)>100 && Color.blue(marker)<30)
                        val red=actual.getPixel(100,160)
                        val green=actual.getPixel(230,160)
                        val blue=actual.getPixel(380,160)
                        assertTrue(Color.red(red)-Color.green(red)>50)
                        assertTrue(Color.green(green)-Color.red(green)>50)
                        assertTrue(Color.blue(blue)-Color.red(blue)>50)
                        assertEquals(NoteFill.MINT.color(true),actual.getPixel(80,400))
                    } else {
                        assertEquals(0,Color.red(actual.getPixel(140,320)))
                        assertEquals(NoteFill.MINT.color(),actual.getPixel(80,400))
                        assertTrue(Color.red(actual.getPixel(10,10)) in (if (name=="day") 255..255 else 210..218))
                    }
                }
                guide.clear()
                assertFalse(thumbnail.isRecycled)
                assertEquals(stamp,thumbnail.generationId)
                for ((key,pair) in cached) {
                    assertSame(pair.first,pdf.peek(key))
                    assertFalse(pair.first.isRecycled)
                    assertEquals(pair.second,pair.first.generationId)
                }
            }
        }
        val after=export("after")
        assertArrayEquals(before.first,after.first)
        assertEquals(before.second.size,after.second.size)
        before.second.zip(after.second).forEach { (a,b) -> assertArrayEquals(a,b) }
        val png=BitmapFactory.decodeByteArray(after.first,0,after.first.size)
        fun pixel(x: Int,y: Int)=png.getPixel(x*png.width/320,y*png.height/260)
        assertEquals(Color.WHITE,pixel(5,5))
        assertEquals(Color.RED,pixel(50,80))
        assertEquals(Color.GREEN,pixel(115,80))
        assertEquals(Color.BLUE,pixel(190,80))
        assertEquals(Color.BLACK,pixel(70,160))
        assertEquals(NoteFill.MINT.color(),pixel(40,200))
        assertArrayEquals(raw,source.readBytes())
        assertSame(scene,pane.scene)
    }

    @Test fun allFourGripTypesRotateOffAxisAndOnlyPostUpAcknowledgementDropsTheHint() {
        note().use { h ->
            val box=Bounds(170f,190f,398f,304f)
            val stored=runBlocking {
                model.rich!!.assets.store(Bitmap.createBitmap(72,36,Bitmap.Config.ARGB_8888).apply {
                    eraseColor(0xff228084.toInt())
                })
            }
            val items=listOf(TextElement("t",box,Color.BLACK,1,"- [x] Learn",rotation=.31f,
                alignment=TextAlignment.CENTER,fill=NoteFill.BUTTER,border=true),
                ImageElement("i",box,-1,2,stored.name,rotation=.31f),
                ShapeElement("s",box,Color.BLUE,3,rotation=.31f),
                ExcerptCardElement("c",box,Color.BLACK,4,"card",rotation=.31f,assetName=stored.name))
            for ((index,item) in items.withIndex()) {
                pane.add(item)
                model.selectElement(pane,item.id)
                h.show()
                val original=pane.scene
                val pose=pane.selectionFrame()!!
                val tr=pane.viewport
                val density=h.view.resources.displayMetrics.density
                val grip=tr.screen(pose.handle(TURN_GAP_DP*density/tr.scale))
                val center=tr.screen(pose.center)
                val right=center+Vec2((grip-center).length(),0f)
                val t=1000L+index*2000L
                h.event(t,ACTION_DOWN,true,grip.x to grip.y)
                h.event(t+15,ACTION_MOVE,true,right.x to right.y)
                assertSame(original,pane.scene)
                val turn=h.view.overlay.preview as Preview.Rotate
                assertEquals(90f,turn.pose.degrees,0f)
                assertEquals(setOf(item.id),turn.ids)
                assertTrue(h.current.painter.frame.sheets.single().hiddenIds.isEmpty())
                val labels=mutableListOf<String>()
                val bitmap=Bitmap.createBitmap(800,1080,Bitmap.Config.ARGB_8888)
                h.view.overlay.draw(object : Canvas(bitmap) {
                    override fun drawText(text: String,x: Float,y: Float,paint: Paint) {
                        labels += text
                        super.drawText(text,x,y,paint)
                    }
                })
                assertTrue("Bubble $labels",labels.contains("90°"))
                h.advance()
                assertEquals(turn.ids,h.current.painter.frame.sheets.single().hiddenIds)
                val hidden=h.current.tickets.last()
                h.event(t+40,ACTION_UP,true,right.x to right.y)
                assertEquals(90f,pane.selectionFrame()!!.degrees,0f)
                assertTrue(h.view.overlay.waiting)
                assertTrue(h.current.painter.frame.sheets.single().hiddenIds.isEmpty())
                h.current.painter.presented(hidden)
                h.advance()
                assertTrue(h.view.overlay.waiting)
                assertTrue(h.current.tickets.last()>hidden)
                h.current.present()
                h.advance()
                assertNull(h.view.overlay.preview)
                assertTrue(h.current.previews.isEmpty())
                val committed=pane.scene
                pane.undo()
                assertEquals(original,pane.scene)
                pane.redo()
                assertEquals(committed,pane.scene)
                pane.undo()
                pane.undo()
                assertTrue(pane.scene.elements.isEmpty())
            }
        }
    }

    @Test fun mixedSelectionKeepsOnePivotAcrossZeroAndGestureCancellationRestoresTheEntireGroup() {
        note().use { h ->
            val photo=Bitmap.createBitmap(240,120,Bitmap.Config.ARGB_8888)
            photo.eraseColor(0xff166967.toInt())
            val brush=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=0xffd8efe0.toInt(); strokeWidth=6f }
            val g=Canvas(photo)
            for (i in 0..5) g.drawLine(6f+i*36,96f,32f+i*36,20f,brush)
            val image=runBlocking { model.rich!!.assets.store(photo) }
            val items=listOf(
                TextElement("title",Bounds(144f,196f,385f,266f),Color.BLACK,1,"- [x] Vector\n- [ ] Read",
                    fontSize=21f,alignment=TextAlignment.CENTER,fill=NoteFill.BUTTER,border=true),
                ShapeElement("shape",Bounds(110f,170f,414f,434f),0xff704d8d.toInt(),2,lineWidth=4f),
                ImageElement("photo",Bounds(125f,292f,255f,357f),-1,3,image.name),
                ExcerptCardElement("card",Bounds(280f,292f,399f,372f),Color.BLACK,4,"source",
                    assetName=image.name,sourceTitle="PDF"),
                line("line",404f,BrushType.BALLPOINT,0xff173c67.toInt(),8f,1f))
            items.forEach(pane::add)
            model.setTools(pane.tools.copy(tool=Tool.LASSO))
            pane.lasso(Bounds(10f,144f,448f,460f).corners)
            assertEquals(5,pane.selected.size)
            h.show()
            await { model.rich!!.images.get(image.name)!=null }
            val cached=model.rich!!.images.get(image.name)
            val first=pane.selectionFrame()!!
            val tr=pane.viewport
            val center=tr.screen(first.center)
            val density=h.view.resources.displayMetrics.density
            val gap=TURN_GAP_DP*density/tr.scale
            fun at(degrees: Float) = tr.screen(first.copy(degrees=degrees).handle(gap))
            val originals=mutableListOf(pane.scene)
            val steps=listOf(315f,0f,45f)
            for ((i,target) in steps.withIndex()) {
                h.show()
                val t=1000L+i*1000L
                val start=tr.screen(pane.selectionFrame()!!.handle(gap))
                fun move(degrees: Float,action: Int,ts: Long) {
                    val p=at(degrees)
                    h.event(ts,action,false,p.x to p.y)
                }
                h.event(t,ACTION_DOWN,false,start.x to start.y)
                if (i==1) {
                    for (a in listOf(330f,355.9f,356f,359f,0f,3f,4.1f,358f)) {
                        move(a,ACTION_MOVE,t+10+a.toLong()%10)
                        val p=(h.view.overlay.preview as Preview.Rotate).pose
                        assertEquals(snapDegrees(a),p.degrees,.001f)
                    }
                }
                move(target,ACTION_MOVE,t+30)
                val preview=h.view.overlay.preview as Preview.Rotate
                assertEquals(5,preview.elements.size)
                assertSame(cached,model.rich!!.images.get(image.name))
                assertEquals(first.center,preview.pose.center)
                assertTrue(h.view.overlay.movingNow)
                h.view.overlay.draw(Canvas(Bitmap.createBitmap(800,1080,Bitmap.Config.ARGB_8888)))
                h.advance()
                val frame=h.current.painter.frame
                assertEquals(pane.selected,frame.sheets.single().hiddenIds)
                if (i==2) {
                    val bitmap=Bitmap.createBitmap(800,1080,Bitmap.Config.ARGB_8888)
                    val canvas=Canvas(bitmap)
                    h.current.painter.drawScene(canvas,800,1080,frame)
                    h.view.overlay.draw(canvas)
                    bitmap.save("mixed-turn")
                    val pos=tr.screen(preview.pose.point(Vec2(264f,256f)))
                    assertEquals(NoteFill.BUTTER.color(),bitmap.getPixel(pos.x.toInt(),pos.y.toInt()))
                }
                move(target,ACTION_UP,t+50)
                originals += pane.scene
                assertEquals(target,pane.selectionFrame()!!.degrees,0f)
                assertEquals(center,tr.screen(pane.selectionFrame()!!.center))
                assertTrue(h.current.previews.isEmpty())
            }
            h.show()
            val grip=at(45f)
            val end=at(77f)
            h.event(6000,ACTION_DOWN,false,grip.x to grip.y)
            h.event(6020,ACTION_MOVE,false,end.x to end.y)
            assertEquals(77f,(h.view.overlay.preview as Preview.Rotate).pose.degrees,.001f)
            h.event(6040,ACTION_CANCEL,false,end.x to end.y)
            assertNull(h.view.overlay.preview)
            assertTrue(h.current.painter.frame.sheets.single().hiddenIds.isEmpty())
            assertSame(originals.last(),pane.scene)
            h.event(7000,ACTION_DOWN,true,grip.x to grip.y)
            h.event(7020,ACTION_MOVE,true,end.x to end.y)
            assertTrue(h.view.overlay.preview is Preview.Rotate)
            h.event(7040,ACTION_MOVE,true,Float.NaN to end.y)
            assertNull(h.view.overlay.preview)
            assertSame(originals.last(),pane.scene)
            for (i in 2 downTo 0) { pane.undo(); assertEquals(originals[i],pane.scene) }
            for (i in 1..3) { pane.redo(); assertEquals(originals[i],pane.scene) }
        }
    }

    @Test fun temporaryEraserHasVisibleRangeOnBothPapersAndReleasesToUnchangedPixels() {
        note().use { h ->
            assertFalse(model.settings.showHover)
            pane.add(line("line",250f,BrushType.BALLPOINT,Color.BLACK,3f,1f))
            model.setTools(pane.tools.copy(eraserRadius=Eraser.LARGE))
            val painter = h.current.painter
            fun capture() = Bitmap.createBitmap(800,1080,Bitmap.Config.ARGB_8888).apply {
                val canvas = Canvas(this)
                painter.drawScene(canvas,width,height,painter.frame)
                h.view.children.filter { it !is SurfaceView && it.visibility == View.VISIBLE }.forEach { it.draw(canvas) }
            }
            for ((index,dark) in listOf(false,true).withIndex()) {
                model.dark = dark
                h.show()
                val tr = pane.viewport
                val p = tr.screen(Vec2(215f,250f))
                val time = 1000L+500L*index
                h.event(time,ACTION_HOVER_ENTER,true,p.x to p.y)
                val before = capture()
                h.view.sendPointer(time+20,ACTION_HOVER_MOVE,true,p.x to p.y,buttons=BUTTON_STYLUS_PRIMARY)
                val guide = capture()
                guide.save(if (dark) "eraser-night" else "eraser-day")
                val x = p.x.toInt()
                val y = (p.y-Eraser.LARGE*tr.scale).roundToInt()
                val paper = Color.luminance(before.getPixel(x,y))
                val contrast = (y-2..y+2).maxOf {
                    val ink = Color.luminance(guide.getPixel(x,it))
                    (max(ink,paper)+.05f)/(min(ink,paper)+.05f)
                }
                assertTrue("working ring contrast $contrast",contrast >= 3f)
                h.event(time+40,ACTION_HOVER_MOVE,true,p.x to p.y)
                assertTrue(before.sameAs(capture()))
                h.event(time+60,ACTION_HOVER_EXIT,true,p.x to p.y)
                assertTrue(h.current.previews.isEmpty())
            }
        }
    }

    @Test fun actualStylusTapsToggleTheAlignedTaskOnRotatedCardsButNotTheOldLeftEdge() {
        note().use { h ->
            val entries = listOf(TextAlignment.CENTER,TextAlignment.RIGHT)
            for ((i,align) in entries.withIndex()) {
                val text = TextElement("task$i",Bounds(64f,140f,498f,310f),Color.BLACK,1,
                    "- [ ] Review",rotation=if (i==0) .35f else -.25f,fontSize=24f,
                    alignment=align,fill=NoteFill.MINT,border=true)
                pane.add(text)
                model.setTools(pane.tools.copy(tool=Tool.LASSO))
                h.show()
                // Locate the drawn rectangle from actual pixels, then transform
                // the hit into the real rotated pane, independent of taskAt.
                val bitmap=Bitmap.createBitmap(600,800,Bitmap.Config.ARGB_8888)
                RichDrawing.text(Canvas(bitmap),text.copy(rotation=0f))
                val y=163
                val left=(80..490).first { Color.red(bitmap.getPixel(it,y))<100 }
                assertTrue(left > if (i==0) 160 else 300)
                fun tap(x: Float,t: Long) {
                    val world=text.toWorld(Vec2(x,y.toFloat()))
                    val p=pane.viewport.screen(world)
                    h.event(t,ACTION_DOWN,true,p.x to p.y)
                    h.event(t+35,ACTION_UP,true,p.x to p.y)
                }
                tap(text.x+12,1000L+i*3000)
                assertSame(text,pane.element(text.id))
                tap(left+9f,1800L+i*3000)
                assertEquals(text.copy(markdownText="- [x] Review"),pane.element(text.id))
                assertNull(model.rich!!.draft)
                pane.undo()
                assertEquals(text,pane.element(text.id))
                pane.undo()
                assertTrue(pane.scene.elements.isEmpty())
            }
        }
    }
}
