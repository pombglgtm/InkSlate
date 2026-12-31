package com.inkslate.notes

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.MotionEvent.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.SemanticsActions
import androidx.core.view.descendants
import androidx.compose.ui.text.AnnotatedString
import com.inkslate.canvas.*
import com.inkslate.pdf.PdfNight
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class StudyUiTest : StudyFixture() {
    @Test @Config(qualifiers="w420dp-h810dp-mdpi")
    fun narrowMarginEditorHasIndependentStopsPreviewResetAndOriginalCropExportIsOptIn() {
        val pdf = openPdf()
        val launches = mutableListOf<ExportRequest>()
        ComposePanel { Editor(pdf,pdf.book!!,pdf.life) { launches+=it } }.use { ui ->
            ui.click("更多")
            ui.click("页面留白")
            ui.click("+50%")
            ui.click("下")
            ui.click("+30%")
            ui.click("上")
            ui.click("+50%")
            ui.click("左")
            ui.edit { ui.label("左侧留白百分比")[SemanticsActions.SetProgress].action!!(30f) }
            ui.click("点阵")
            ui.click("应用到全本所有页")
            ui.snapshot().proof("ui/margins")
            ui.click("应用到全本")
            settled()
            ui.idle()
            for (row in pdf.pages) assertEquals(MarginRatios(.3f,.5f,.5f,.3f,PageTemplate.DOTTED)
                .on(row.width,row.height),row.margins)
            ui.click("页面与目录")
            ui.click("管理第 1 页")
            ui.edit { ui.popup("页面留白")[SemanticsActions.OnClick].action!!() }
            ui.click("重置留白")
            ui.click("应用留白")
            settled()
            ui.idle()
            assertEquals(PageMargins(),pdf.pages[0].margins)
            assertTrue(pdf.pages[1].margins.expanded)
            for (crop in listOf(true,false)) {
                ui.click("更多")
                ui.click("导出")
                if (crop) {
                    ui.click("仅导出原 PDF 区域（忽略留白）")
                    ui.snapshot().proof("ui/export-crop")
                }
                ui.click(Output.VECTOR.label)
                assertEquals(crop,launches.last().originalOnly)
            }
        }
    }

    @Test @Config(qualifiers="w420dp-h810dp-mdpi")
    fun largeFrameToolbarLeavesRoomForTheSecondTapInTheCanvas() {
        val pdf = openPdf()
        val link = capture(pdf,Bounds(.1f,.24f,.7f,.54f))
        // A zoomed-in rectangle can extend past both edges of a short pane.
        val box = Bounds(0f,-10f,360f,564f)
        var taps = 0
        ComposePanel {
            Box(Modifier.size(360.dp,300.dp)) {
                Box(Modifier.fillMaxSize().clickable { taps++ })
                ExcerptToolbar(pdf,ExcerptBar(link,box))
            }
        }.use { ui ->
            ui.label("跳转至引用处")
            val down = android.os.SystemClock.uptimeMillis()
            for (action in listOf(ACTION_DOWN,ACTION_UP)) {
                val event = android.view.MotionEvent.obtain(down,down+action*12L,action,box.center.x,box.center.y,0)
                try { ui.root.dispatchTouchEvent(event) } finally { event.recycle() }
            }
            ui.idle()
            assertEquals(1,taps)
            assertSame(pdf,space.current)
        }
    }

    @Test @Config(qualifiers="w1024dp-h780dp-mdpi")
    fun sidebarTracksBothScopesLinkNavigationNoteAndConfirmedDeletion() {
        val pdf = openPdf()
        val region = Bounds(.1f,.24f,.7f,.54f)
        val link = capture(pdf,region)
        val note = space.visible.last()
        pdf.jump(1)
        settled()
        ComposePanel { WorkspaceUi(space) }.use { ui ->
            ui.click("摘录栏 · 1 条")
            ui.label("本页暂无摘录")
            ui.click("全书摘录")
            ui.label("暂无备注")
            await { ui.idle(); runCatching { ui.label("第 1 页摘录截图") }.isSuccess }
            ui.click("编辑备注")
            val text = "对照图表 · 水位变化 35%_A"
            ui.edit { ui.find { SemanticsActions.SetText in it }[SemanticsActions.SetText].action!!(AnnotatedString(text)) }
            ui.snapshot().proof("ui/note")
            ui.click("完成")
            settled()
            await { pdf.document!!.excerpts[0]?.first()?.link?.note==text }
            ui.idle()
            ui.label(text)
            ui.snapshot().proof("ui/excerpts")
            ui.click("第 1 页 · ${note.book!!.title}")
            settled()
            ui.idle()
            assertEquals(0,pdf.index)
            assertFalse(pdf.rich!!.excerptPanel)
            pdf.rich!!.excerptBar = ExcerptBar(link,Bounds(120f,152f,312f,265f))
            ui.idle()
            repeat(3) { ui.idle() } // Allow the canvas double-tap window to expire.
            ui.label("备注")
            ui.snapshot().proof("ui/toolbar")
            ui.click("跳转至引用处")
            settled()
            ui.idle()
            assertSame(note,space.current)
            assertEquals(link.excerptId,note.active!!.scene.cards.single().excerptId)
            space.focus(pdf)
            ui.idle()
            ui.click("摘录栏 · 1 条")
            ui.click("删除")
            ui.label("仅解除链接（保留笔记中的摘录图片）")
            ui.click("连同删除笔记里的摘录卡片")
            ui.snapshot().proof("ui/delete")
            ui.click("确认删除")
            settled()
            await { pdf.document!!.excerptCount==0 }
            ui.idle()
            assertTrue(note.active!!.scene.cards.isEmpty())
            assertNull(runBlocking { dao.link(link.excerptId) })
            ui.click("关闭摘录栏")
            ui.click("更多")
            ui.click("显示原文摘录框")
            assertFalse(note.settings.showExcerptFrames)
            ui.click("更多")
            ui.click("切换上下分屏")
            assertEquals(SplitOrientation.VERTICAL,space.orientation)
            ui.snapshot().proof("ui/split")
        }
    }

    @Test fun dimKeepsOriginalInkInsideTheCropAndLiftsItOnAllFourDarkMargins() {
        val pdf = openPdf()
        val pane = pdf.active!!
        val edges = PageMargins(80f,80f,60f,60f)
        val sheet = Sheet(pane,ViewportTransform(),400f,300f,PageTemplate.BLANK,null,false,
            pdf=pdf.pdf!!.tiles,margins=edges,baseWidth=240f,baseHeight=180f)
        val color = 0xff18243a.toInt()
        fun stroke(id: String,x1: Int,y1: Int,x2: Int,y2: Int,marker: Boolean=false) =
            StrokeElement(id,if (marker) BrushType.HIGHLIGHTER else BrushType.BALLPOINT,
                color,12f,if (marker) .5f else 1f,
                listOf(StrokePoint(x1.toFloat(),y1.toFloat(),1f,0f,0f,0),
                    StrokePoint(x2.toFloat(),y2.toFloat(),1f,0f,0f,20)),0)
        pane.add(stroke("marker",22,100,376,100,true))
        pane.add(stroke("cross",22,150,376,150))
        pane.add(stroke("column",202,20,202,280))
        val frame = Frame(listOf(sheet),true,1,PdfNight.DIM)
        val image = Bitmap.createBitmap(400,300,Bitmap.Config.ARGB_8888)
        InkRenderer().drawScene(Canvas(image),400,300,frame)
        assertEquals(0xff22282f.toInt(),image.getPixel(48,20))
        assertEquals(0xffd6d7d9.toInt(),image.getPixel(172,80))
        val lifted = inkColor(color,true)
        for (x in 32..368) {
            assertEquals("horizontal $x",if (x in 80..319) color else lifted,image.getPixel(x,150))
        }
        for (y in 30..270) {
            assertEquals("vertical $y",if (y in 60..239) color else lifted,image.getPixel(202,y))
        }
        assertTrue(android.graphics.Color.red(image.getPixel(56,100)) > 80)
        val veil = ResizeVeil(app)
        snapshotTestHeadroom(400,300)
        veil.cover(frame,400,300,1,1)
        assertTrue(image.sameAs(checkNotNull(veil.snapshot)))
        veil.clear()
        image.proof("screen/dim-boundary")
    }

    @Test fun fractionalDimClipIsIdenticalInRealFrontPacketsFreehandAndStraightMarkerOverlay() {
        val pdf = openPdf()
        pdf.margins(pdf.pages.first(),false,MarginRatios(.5f,.5f,.3f,.3f))
        settled()
        pdf.dark = true
        pdf.settings.changePdfNight(PdfNight.DIM)
        val pane = pdf.active!!
        val color = 0xff18243a.toInt()
        pdf.setTools(pane.tools.copy(tool=Tool.INK,preset=Preset(BrushType.BALLPOINT,color,10f)))
        InkViewHarness(pdf,lifecycle=pdf.life,nativeWindow=true).use { h ->
            h.resize(781,931)
            h.current.present()
            h.advance()
            val frame = h.current.painter.frame
            val sheet = frame.sheets.first()
            val edge = sheet.pdfClip().l.toInt()
            val y = (sheet.pdfClip().t+80).toInt()
            assertEquals(PdfNight.DIM,frame.night)
            h.event(1000,ACTION_DOWN,true,64f to y.toFloat())
            h.event(1020,ACTION_MOVE,true,486f to y.toFloat())
            val segment = h.current.previews.last()
            assertEquals(sheet.pdfClip(),segment.dimClip)
            assertFalse(segment.dark)
            fun bitmap() = Bitmap.createBitmap(781,931,Bitmap.Config.ARGB_8888)
            val renderer = InkRenderer(failed={ _,error -> throw error })
            val front = bitmap()
            renderer.front.begin(segment.gesture)
            h.current.previews.forEach { renderer.onDrawFrontBufferedLayer(Canvas(front),781,931,it) }
            for (x in 80..456) assertEquals("front x=$x",if (x<edge) inkColor(color,true) else color,front.getPixel(x,y))
            h.event(1030,ACTION_UP,true,491f to y.toFloat())
            h.current.present()
            h.advance()
            val live = bitmap()
            renderer.drawScene(Canvas(live),781,931,h.current.painter.frame)
            for (x in 80..456) assertEquals("scene x=$x",front.getPixel(x,y),live.getPixel(x,y))
            pdf.setTools(pane.tools.copy(tool=Tool.INK,preset=Preset(BrushType.HIGHLIGHTER,color,25f,.5f)))
            val next = y+60
            h.event(2000,ACTION_DOWN,true,68f to next.toFloat())
            h.event(2020,ACTION_MOVE,true,490f to next.toFloat())
            assertTrue(h.view.overlay.preview is Preview.Strip)
            val high = bitmap()
            h.view.overlay.draw(Canvas(high))
            for (x in 90..452) {
                val pixel = high.getPixel(x,next)
                assertEquals("one opacity x=$x",128,Color.alpha(pixel))
                assertEquals(Color.red(if (x<edge) inkColor(color,true) else color).toDouble(),Color.red(pixel).toDouble(),1.0)
            }
            h.event(2040,ACTION_UP,true,490f to next.toFloat())
            val committed = bitmap()
            renderer.drawScene(Canvas(committed),781,931,h.current.painter.frame)
            assertTrue(Color.red(committed.getPixel(103,next))>80)
            assertEquals(color,pane.scene.elements.filterIsInstance<StrokeElement>().last().colorArgb)
            // The front and overlay are transparent planes. Composite them over the
            // same backdrop for the proof files, after checking the raw alpha above.
            for ((name,plane) in listOf("front" to front,"overlay" to high)) {
                val proof = bitmap()
                Canvas(proof).apply { drawColor(Color.GRAY); drawBitmap(plane,0f,0f,null) }
                proof.proof("screen/dim-$name")
            }
            committed.proof("screen/dim-committed")
        }
    }

    /** SurfaceView layers are transparent in View.draw(). Rasterize each live model through
     * the production painter at the measured window size, then compose the real UI above it. */
    private fun ComposePanel.layerProof(name: String) {
        val ui = snapshot()
        val host = root.descendants.filterIsInstance<ViewRootForTest>().first().view
        val origin = IntArray(2)
        host.getLocationInWindow(origin)
        val image = Bitmap.createBitmap(ui.width,ui.height,Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        canvas.drawColor(Color.WHITE)
        val cameras = inkViews()
        assertEquals(2,cameras.size)
        space.visible.zip(cameras).forEach { (owner,view) ->
            val xy = IntArray(2)
            view.getLocationInWindow(xy)
            InkViewHarness(owner,nativeWindow=true).use { h ->
                h.resize(view.width,view.height)
                h.current.present()
                h.advance()
                val frame = h.current.painter.frame
                val first = frame.sheets.first()
                assertSame(owner.active,first.pane)
                if (first.pdf!=null) {
                    val preview = first.keys.first()
                    await { first.pdf.drawable(preview)!=null }
                } else {
                    val picture = owner.active!!.scene.cards.single()
                    await { first.images?.get(picture.assetName)!=null }
                }
                val save = canvas.save()
                canvas.translate((xy[0]-origin[0]).toFloat(),(xy[1]-origin[1]).toFloat())
                canvas.clipRect(0,0,view.width,view.height)
                InkRenderer().drawScene(canvas,view.width,view.height,frame)
                canvas.restoreToCount(save)
            }
        }
        canvas.drawBitmap(ui,0f,0f,null)
        for (x in 0 until ui.width step 16) for (y in 0 until ui.height step 16)
            assertEquals(255,Color.alpha(image.getPixel(x,y)))
        image.proof("ui/$name")
    }

    @Test @Config(qualifiers="w1080dp-h930dp-mdpi")
    fun measuredSurfaceAndOverlayCompositesRetainTheSameTwoCameras() {
        val pdf = openPdf()
        val ref = capture(pdf,Bounds(.08f,.19f,.74f,.56f))
        val note = space.visible.last()
        pdf.margins(pdf.pages.first(),false,MarginRatios(.3f,.5f,.3f,.3f,PageTemplate.GRID))
        settled()
        val text = "对照图表，比较各次观测的水位差。"
        runBlocking { dao.updateNote(ref,text) }
        await { pdf.document!!.excerpts[0]?.single()?.link?.note==text }
        pdf.active!!.add(TextElement("answer",Bounds(806f,401f,1050f,520f),0xff15586b.toInt(),0,
            "## 水位变化\n第 5 次涨幅最大",fontSize=21f))
        note.active!!.add(TextElement("title",Bounds(140f,175f,699f,281f),0xff15586b.toInt(),4,
            "## 观测记录\n比较 6 组读数",fontSize=26f))
        space.stop(5000)
        home.dismissNotice()
        ComposePanel { WorkspaceUi(space) }.use { ui ->
            val views = ui.inkViews()
            ui.layerProof("comparison")
            ui.click("摘录栏 · 1 条")
            await { ui.idle(); runCatching { ui.label("第 1 页摘录截图") }.isSuccess }
            ui.label(text)
            ui.layerProof("comparison-panel")
            ui.click("关闭摘录栏")
            space.switchOrientation()
            ui.idle()
            ui.label("上下分屏")
            ui.layerProof("comparison-vertical")
            assertEquals(views,ui.inkViews())
        }
    }

    @Test fun actualPdfSheetFramesAndThumbnailShareTheSameInsetWithNoOverlayLeak() {
        val pdf = openPdf()
        val region = Bounds(.1f,.24f,.7f,.54f)
        val link = capture(pdf,region)
        pdf.margins(pdf.pages[0],false,MarginRatios(.3f,.5f,.5f,.3f,PageTemplate.GRID))
        settled()
        pdf.active!!.add(TapeElement("margin",Bounds(22f,131f,113f,187f),0xffeb2046.toInt(),0))
        space.stop(5000)
        val row = pdf.pages[0]
        val thumb = runBlocking { pdf.thumbnailFor(row) }
        assertEquals(row.totalW/row.totalH,thumb.width.toFloat()/thumb.height,.01f)
        assertEquals(0xffeb2046.toInt(),thumb.getPixel(60*thumb.width/1080,152*thumb.height/1440))
        thumb.proof("screen/pdf-thumb")
        InkViewHarness(pdf,nativeWindow=true,lifecycle=pdf.life).use { h ->
            h.current.present()
            h.advance()
            val initial = h.current.painter.frame
            val first = initial.sheets.first()
            assertEquals(row.pdfRect,first.pdfRect)
            assertEquals(link,first.excerpts.single().link)
            val engine = first.pdf!!
            await { first.keys.isNotEmpty() && engine.drawable(first.keys.first())!=null }
            val painter = InkRenderer()
            val rect = row.pdfRect.excerptArea(region)
            fun render(dark: Boolean,shown: Boolean): Bitmap {
                val img = Bitmap.createBitmap(1080,1440,Bitmap.Config.ARGB_8888)
                val sheet = first.copy(transform=ViewportTransform(),excerpts=if (shown) first.excerpts else emptyList(),
                    keys=first.keys.take(1))
                val frame = Frame(listOf(sheet),dark,1,PdfNight.SMART,shown)
                painter.drawScene(Canvas(img),img.width,img.height,frame)
                img.proof("screen/pdf-$dark-$shown")
                assertEquals(if (dark) 0xff22282f.toInt() else 0xfffffefa.toInt(),img.getPixel(55,73))
                return img
            }
            for (dark in listOf(false,true)) {
                val plain = render(dark,false)
                val marked = render(dark,true)
                assertNotEquals(plain.getPixel(260,620),marked.getPixel(260,620))
                for (x in 0 until marked.width step 4) for (y in 0 until marked.height step 4) {
                    if (Vec2(x.toFloat(),y.toFloat()) !in rect.expand(2f))
                        assertEquals(plain.getPixel(x,y),marked.getPixel(x,y))
                }
            }
        }
    }
}
