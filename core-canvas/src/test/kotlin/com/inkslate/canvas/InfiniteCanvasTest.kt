package com.inkslate.canvas

import kotlin.test.*

class InfiniteCanvasTest {
    private val window = Vec2(2560f,1600f)
    private val corners = Bounds(-50000f,-50000f,50000f,50000f).corners
    private val empty = PageScene("board",840f,1188f)
    private val page = empty.copy(elements=corners.mapIndexed { i,p ->
        StrokeElement("$i",BrushType.BALLPOINT,-1,4f,1f,listOf(p,p+Vec2(60f,0f)).map {
            StrokePoint(it.x,it.y,.6f,0f,0f,1)
        },i)
    })

    @Test fun farApartCornersAndMarginsFitEvenBelowThePagedMinimumWithoutWalkingEveryCell() {
        assertNull(empty.contentBounds())
        val content = assertNotNull(page.contentBounds())
        assertTrue(content.l < -50000 && content.r > 50060)
        val tr = InfiniteCanvas.fit(window,page)
        assertTrue(tr.scale in .014f.. .016f)
        val safe = Bounds(23f,23f,2537f,1577f)
        for (corner in content.corners) assertTrue(tr.screen(corner) in safe)
        val grid = InfiniteCanvas.grid(tr,window)
        assertTrue(grid.columns.count().toLong()*grid.rows.count() < 30000)
        assertEquals(ViewportTransform.MIN,ViewportTransform().zoom(.0001f,window).scale)
        assertEquals(window*.5f,InfiniteCanvas.home(window).screen(Vec2(0f,0f)))
    }

    @Test fun fourQuadrantsSupportPreciseEraseLassoAndUndo() {
        val pane = DocumentPaneSession("board",page)
        for ((i,point) in corners.withIndex()) {
            val box = Bounds.of(listOf(point)).expand(8f)
            assertEquals("$i",pane.visible(box).single().id)
            pane.lasso(box.corners)
            assertEquals(setOf("$i"),pane.selected)
            pane.erase(listOf(point+Vec2(30f,0f)),5f,EraseMode.PRECISION_SPLIT)
            assertEquals(5,pane.scene.elements.size)
            assertTrue(pane.visible(Bounds.of(listOf(point+Vec2(30f,0f))).expand(1f)).isEmpty())
            pane.undo()
            pane.erase(listOf(point),5f,EraseMode.STROKE)
            assertTrue(pane.visible(box).isEmpty())
            pane.undo()
            assertEquals(page,pane.scene)
        }
    }

    @Test fun pivotAndPanAreStableOnRegularAndOverviewScales() {
        val pivot = Vec2(310f,824f)
        val pan = Vec2(-233f,131f)
        val home = InfiniteCanvas.home(window)
        val tiny = InfiniteCanvas.navigate(home,pivot,pan,.02f)
        assertEquals(.15f,tiny.scale)
        assertTrue((tiny.screen(home.world(pivot))-pivot-pan).length() < .001f)
        assertEquals(12f,InfiniteCanvas.navigate(tiny,pivot,pan,500f).scale)
        val overview = InfiniteCanvas.fit(window,page)
        val next = InfiniteCanvas.navigate(overview,pivot,pan,1.25f)
        assertTrue(next.scale > overview.scale && next.scale < .03f)
        assertTrue((next.screen(overview.world(pivot))-pivot-pan).length() < .002f)
    }

    @Test fun fingerContinuingOutsideASmallOverviewCannotInvertPanLimits() {
        val extreme = ViewportTransform(.00004f,Vec2(100f,100f),extended=true)
        val result = InfiniteCanvas.navigate(extreme,Vec2(-700f,-1500f),Vec2(-30f,-19f),1.03f)
        assertTrue(result.scale > extreme.scale)
        assertTrue(result.offset.writable())
    }
}
