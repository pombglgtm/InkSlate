package com.inkslate.notes

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.MotionEvent.*
import com.inkslate.canvas.*
import com.inkslate.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Test
import org.junit.Assert.*
import org.robolectric.annotation.GraphicsMode

internal class StudyMarginsTest : StudyFixture() {
    private val ratios = MarginRatios(.3f,.5f,.5f,.3f,PageTemplate.GRID)

    @Test fun dualWriterFinishesLiveStrokeOnceRetiresBothHistoriesAndIgnoresStaleEditor() {
        val a = openPdf()
        val b = duplicate(a)
        val row = a.pages[0]
        val old = a.active!!
        val peer = b.active!!
        old.add(ShapeElement("old",Bounds(50f,94f,126f,125f),-1,0))
        peer.selectOnly("old")
        InkViewHarness(a,lifecycle=a.life).use { left ->
            InkViewHarness(b,lifecycle=b.life).use { right ->
                left.current.present()
                left.advance()
                left.event(1000,ACTION_DOWN,true,110f to 150f)
                left.event(1010,ACTION_MOVE,true,300f to 150f)
                assertTrue(a.life.writing)
                val veil = right.view.veil
                veil.cover(right.current.painter.frame,160,220,31,52)
                assertNotNull(veil.snapshot)
                b.margins(row,false,ratios)
                settled()
                assertNull(veil.snapshot)
                assertFalse(a.life.writing)
                assertNotSame(a.active,old)
                assertNotSame(b.active,peer)
                assertSame(a.active!!.scene,b.active!!.scene)
                assertEquals(2,old.scene.elements.size)
                assertTrue(old.scene.elements.last() is StrokeElement)
                val moved = old.scene.reframe(600f,800f,PageMargins(),ratios.on(600f,800f))
                assertEquals(moved,a.active!!.scene)
                assertEquals(moved.width,a.pages[0].totalW,0f)
                assertTrue(b.active!!.selected.isEmpty())
                assertEquals("old",a.active!!.visible(Bounds(240f,505f,241f,506f)).single().id)
                assertTrue(a.active!!.visible(Bounds(60f,105f,61f,106f)).isEmpty())
                a.edit { undo() }
                b.edit { redo() }
                assertEquals(moved,b.active!!.scene)
                old.undo()
                old.add(TextElement("late",Bounds(30f,100f,90f,120f),-1,3,"迟到"))
                space.stop(5000)
                assertEquals(moved,runBlocking { app.store.read(row.documentId,row.id).scene })
                assertEquals(a.pages,runBlocking { dao.pages(row.documentId) })
            }
        }
    }

    @Test fun realCaptureRejectsMarginStartsClipsTheFarEdgeAndFollowsTheSamePixelsAfterReframe() {
        val pdf = openPdf()
        pdf.margins(pdf.pages[0],false,ratios)
        settled()
        val row = pdf.pages[0]
        val area = row.pdfRect
        InkViewHarness(pdf,lifecycle=pdf.life).use { h ->
            h.current.present()
            h.advance()
            val sheet = h.current.painter.frame.sheets.first()
            fun screen(x: Float,y: Float) = sheet.transform.screen(Vec2(x,y)).let { it.x to it.y }
            val start = screen(area.l+150,area.t+200)
            val end = screen(area.r+64,area.t+400)
            pdf.rich!!.capturing = true
            h.event(1000,ACTION_DOWN,true,screen(area.l-96,area.t+180))
            h.event(1040,ACTION_MOVE,true,start)
            h.event(1120,ACTION_UP,true,start)
            assertNull(space.capture)
            assertEquals("请在 PDF 原页上框选",pdf.message)
            assertTrue(pdf.rich!!.capturing)
            h.event(1500,ACTION_DOWN,false,start)
            h.event(1560,ACTION_MOVE,false,screen(area.r-40,area.t+355))
            h.event(1620,ACTION_UP,false,end)
            assertFalse(pdf.rich!!.capturing)
            assertTrue(h.current.previews.isEmpty())
            assertTrue(pdf.active!!.scene.elements.isEmpty())
        }
        val request = checkNotNull(space.capture)
        space.capture = null
        val region = request.region
        assertEquals(.25f,region.l,1e-6f)
        assertEquals(.25f,region.t,1e-6f)
        assertEquals(1f,region.r,0f)
        assertEquals(.5f,region.b,1e-6f)
        space.createNote(request)
        settled()
        val target = space.visible.last()
        val card = target.active!!.scene.cards.single()
        assertEquals(region,card.normalizedRect)
        await { pdf.document!!.excerptCount==1 }
        for (margins in listOf(MarginRatios(.5f,.75f,.3f,.5f),MarginRatios())) {
            pdf.margins(pdf.pages.first(),false,margins)
            settled()
            space.follow(target,card)
            settled()
            assertEquals(row.id to region,pdf.rich!!.highlight)
            val current = pdf.pages.first()
            val rect = current.pdfRect.excerptArea(region)
            assertEquals(current.marginLeft+150,rect.l,.0001f)
            assertEquals(current.marginTop+200,rect.t,.0001f)
            assertEquals(current.marginLeft+600,rect.r,.0001f)
            assertEquals(current.marginTop+400,rect.b,.0001f)
            assertEquals(region,runBlocking { dao.link(card.excerptId) }!!.rect())
        }
    }

    @Test fun bulkEditOnUnequalPagesRefusesOneRotatedCornerWithoutMovingOtherPages() {
        val a = openPdf()
        val b = duplicate(a)
        b.jump(3)
        settled()
        val start = a.pages
        a.margins(start[0],true,ratios)
        settled()
        val wide = a.pages
        assertSame(wide,b.pages)
        assertEquals(0,a.index)
        assertEquals(3,b.index)
        for ((i,row) in wide.withIndex()) {
            assertEquals(start[i].width,row.width,0f)
            assertEquals(800f,row.height,0f)
            assertEquals(ratios.on(row.width,row.height),row.margins)
        }
        val edge = wide.last().marginLeft
        val text = TextElement("edge",Bounds(edge,460f,edge+90f,500f),-1,0,"边缘",.22f)
        assertTrue(text.bounds.l<edge)
        b.active!!.add(text)
        a.active!!.add(TapeElement("t",Bounds(240f,470f,320f,510f),-1,1))
        val scene = a.active!!.scene
        a.margins(wide[0],true,MarginRatios())
        settled()
        assertTrue(a.message.orEmpty().contains("请先移开或清除后再缩小留白"))
        assertEquals(wide,runBlocking { dao.pages(a.book!!.id) })
        assertSame(scene,a.active!!.scene)
        assertEquals(scene,runBlocking { app.store.read(a.book!!.id,start[0].id).scene })
        b.edit { undo() }
        b.margins(wide[3],true,MarginRatios())
        settled()
        assertEquals(start,b.pages)
        assertEquals(60f,a.active!!.scene.elements.single().bounds.l,0f)
        space.closeTab(b.paneId)
        settled()
        assertSame(a,space.current)
        assertTrue(a.active!!.scene.elements.single() is TapeElement)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun plainFirstPageReplacesBothCoverAndOutlineWithEntireGridAndMarginInk() {
        space.resize(.5f)
        home.create("留白练习",PaperSize.A4,600f,800f,PageTemplate.BLANK)
        settled()
        val model = space.current!!
        val id = model.book!!.id
        fun cover() = runBlocking { withTimeout(10000) { app.covers.images(id).filterNotNull().first() } }
        val before = cover()
        val original = model.pages.first()
        model.margins(original,false,ratios)
        settled()
        assertNull(app.covers.cached(id))
        val row = model.pages.first()
        assertEquals(original.width,row.width,0f)
        assertEquals(original.height,row.height,0f)
        model.active!!.add(TapeElement("margin",Bounds(28f,180f,145f,290f),0xfff24746.toInt(),1))
        space.stop(5000)
        val after = cover()
        assertNotSame(before,after)
        val preview = runBlocking { model.thumbnailFor(row) }
        for ((name,image) in listOf("cover" to after,"outline" to preview)) {
            assertEquals(row.totalW/row.totalH,image.width.toFloat()/image.height,.01f)
            assertEquals(0xfff24746.toInt(),image.getPixel((80*image.width/row.totalW).toInt(),(222*image.height/row.totalH).toInt()))
            image.proof("screen/$name")
        }
        val sheet = Sheet(model.active,ViewportTransform(),row.totalW,row.totalH,PageTemplate.BLANK,null,false,
            margins=row.margins,baseWidth=row.width,baseHeight=row.height)
        val renderer = InkRenderer()
        for (dark in listOf(false,true)) {
            val img = Bitmap.createBitmap(row.totalW.toInt(),row.totalH.toInt(),Bitmap.Config.ARGB_8888)
            renderer.drawScene(Canvas(img),img.width,img.height,Frame(listOf(sheet),dark,1))
            assertEquals(if (dark) 0xff22282f.toInt() else 0xfffffefa.toInt(),img.getPixel(41,81))
            assertNotEquals(img.getPixel(41,81),img.getPixel(41,64))
            img.proof("screen/paper-$dark")
        }
    }
}
