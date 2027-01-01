package com.inkslate.canvas

import org.junit.Assert.*
import org.junit.Test

class PageMarginsTest {
    private val blank = PageMargins()
    private val border = PageMargins(60f,100f,150f,90f,PageTemplate.RULED)
    private val box = Bounds(30f,50f,90f,80f)

    @Test fun allKindsMoveOnceWithoutChangingSourceOrRotationAndRoundTrip() {
        val scene = PageScene("p",200f,300f,listOf(
            StrokeElement("s",BrushType.FOUNTAIN_PEN,-1,3f,.91f,listOf(StrokePoint(32f,40f,.8f,.1f,.2f,15)),1),
            ShapeElement("shape",box,-1,2,.4f),
            ShapeElement("line",box,-1,3,geometry=ShapeGeometry(ShapeKind.LINE,box.corners.take(2))),
            TextElement("text",box,-1,4,"侧栏",.3f),
            ImageElement("image",box,-1,5,"pic.png",.6f,cropRect=Bounds(.2f,.1f,.8f,.8f)),
            ExcerptCardElement("card",box,-1,6,"e",.5f,"clip.png","pdf","src",1,Bounds(.2f,.35f,.6f,.4f)),
            TapeElement("tape",box,-1,7,.1f,revealed=true)))
        val next = scene.reframe(200f,300f,blank,border)
        assertEquals(360f,next.width,0f)
        assertEquals(540f,next.height,0f)
        next.elements.zip(scene.elements).forEach { (after,before) ->
            assertEquals(after.id,before.id)
            assertEquals(after.zIndex,before.zIndex)
            assertEquals(before.bounds.l+60f,after.bounds.l,.0001f)
            assertEquals(before.bounds.t+150f,after.bounds.t,.0001f)
        }
        assertEquals(scene,next.reframe(200f,300f,border,blank))
        val normalized = scene.cards.single().normalizedRect
        val region = border.rect(200f,300f)
        assertEquals(blank.rect(200f,300f).excerptArea(normalized).move(Vec2(60f,150f)),region.excerptArea(normalized))
        assertEquals(Vec2(.2f,.35f),region.excerptPoint(region.excerptArea(normalized).corners.first()))
    }

    @Test fun shrinkingChecksRotatedCornersEvenOfCroppedImagesAndStrokeThickness() {
        val frame = Bounds(60f,200f,110f,220f)
        val rotated = ImageElement("i",frame,-1,0,"img.png",.35f,cropRect=Bounds(.4f,.4f,.6f,.6f))
        assertTrue(rotated.bounds.l > border.left)
        for (item in listOf(rotated,TextElement("t",frame,-1,0,"字",.35f),
            StrokeElement("s",BrushType.FOUNTAIN_PEN,-1,8f,1f,listOf(StrokePoint(63f,200f,1f,0f,0f,0)),0))) {
            val scene = PageScene("p",360f,540f,listOf(item))
            assertEquals("该留白区已有笔迹或内容，请先移开或清除后再缩小留白",
                runCatching { scene.reframe(200f,300f,border,blank) }.exceptionOrNull()?.message)
        }
    }

    private fun marker(x: Float,y: Float) = StrokeElement("mark",BrushType.HIGHLIGHTER,
        0xffffcd33.toInt(),20f,.35f,listOf(StrokePoint(x,y,.5f,0f,0f,0),
            StrokePoint(100f,100f,.5f,0f,0f,10)),0)

    @Test fun aWideHighlightOnTheOppositeEdgeSurvivesPartialShrinkAndReset() {
        for ((margin,stroke) in listOf(
            PageMargins(right=40f) to marker(2f,100f),
            PageMargins(left=40f) to marker(198f,100f),
            PageMargins(bottom=40f) to marker(100f,2f),
            PageMargins(top=40f) to marker(100f,198f))) {
            val page = PageScene("p",200f,200f,listOf(stroke))
            assertTrue(stroke.bounds.corners.any { it !in Bounds(0f,0f,200f,200f) })
            val half = PageMargins(margin.left/2,margin.right/2,margin.top/2,margin.bottom/2)
            val expanded = page.reframe(200f,200f,blank,margin)
            val reduced = expanded.reframe(200f,200f,margin,half)
            assertEquals(page.reframe(200f,200f,blank,half),reduced)
            assertEquals(page,reduced.reframe(200f,200f,half,blank))
        }
    }

    @Test fun translatedInkMayTouchButCannotCrossTheEdgeThatMovesInward() {
        val old = PageMargins(20f,20f,20f,20f)
        fun shift(stroke: StrokeElement,next: PageMargins) =
            PageScene("p",240f,240f,listOf(stroke)).reframe(200f,200f,old,next)
        // Transfer 20 units to the opposite side. The page size stays constant.
        for ((next,touch,cross) in listOf(
            Triple(old.copy(left=0f,right=40f),marker(34f,100f),marker(33f,100f)),
            Triple(old.copy(right=0f,left=40f),marker(206f,100f),marker(207f,100f)),
            Triple(old.copy(top=0f,bottom=40f),marker(100f,34f),marker(100f,33f)),
            Triple(old.copy(bottom=0f,top=40f),marker(100f,206f),marker(100f,207f)))) {
            val edge = shift(touch,next).elements.single().bounds
            assertTrue(edge.l==0f || edge.r==240f || edge.t==0f || edge.b==240f)
            assertEquals("该留白区已有笔迹或内容，请先移开或清除后再缩小留白",
                runCatching { shift(cross,next) }.exceptionOrNull()?.message)
        }
    }

    @Test fun rotatedHiddenCornerBlocksOnlyItsShrinkingEdgeAndWorldGuardStillApplies() {
        val image = ImageElement("i",Bounds(150f,80f,200f,100f),-1,0,"img.png",.35f,
            cropRect=Bounds(.4f,.4f,.6f,.6f))
        assertTrue(image.bounds.r<200f && image.handles().any { it.x>200f })
        val page = PageScene("p",200f,200f,listOf(image))
        val left = PageMargins(left=40f)
        val right = PageMargins(right=40f)
        assertEquals(page,page.reframe(200f,200f,blank,left).reframe(200f,200f,left,blank))
        val extended = page.reframe(200f,200f,blank,right)
        assertEquals("该留白区已有笔迹或内容，请先移开或清除后再缩小留白",
            runCatching { extended.reframe(200f,200f,right,left) }.exceptionOrNull()?.message)
        val remote = page.copy(elements=listOf(marker(WORLD_LIMIT-42f,100f)))
        assertEquals("图元超出安全范围",runCatching { remote.reframe(200f,200f,blank,left) }.exceptionOrNull()?.message)
    }

    @Test fun integerPercentNeverAddsADevicePixelToTheMediaOrCropBox() {
        val ratios = MarginRatios(.3f,.5f,.5f,.3f)
        for (width in listOf(600f,720f,560f,660f)) {
            val page = ratios.on(width,800f)
            assertEquals(width*3f/10f,page.left,0f)
            assertEquals(240f,page.bottom,0f)
            assertEquals(width*18f/10f,page.totalW(width),0f)
            assertEquals(1440f,page.totalH(800f),0f)
        }
    }

    @Test fun openingAndApplyingAgainPreservesExistingFractionalEdgesExactly() {
        val old = PageMargins(141.34827f,76.90015f,544.321f,240.00002f)
        val next = MarginRatios(old.left/720f,old.right/720f,old.top/800f,old.bottom/800f)
        assertEquals(old,next.on(720f,800f,old))
        assertEquals(old.copy(right=360f),next.copy(right=.5f).on(720f,800f,old))
        val content = PageScene("p",old.totalW(720f),old.totalH(800f),
            listOf(TextElement("t",Bounds(-1f,20f,30f,50f),-1,0,"unchanged")))
        assertEquals(content,content.reframe(720f,800f,old,next.on(720f,800f,old)))
    }

    @Test fun fractionalPresetsScaleFromOriginalMediaAndRejectIllegalWorldSizes() {
        val ratios = MarginRatios(.3f,.5f,.5f,.3f,PageTemplate.RULED)
        val scaled = ratios.on(200f,300f)
        assertEquals(border.left,scaled.left,.0001f)
        assertEquals(100f,scaled.right,0f)
        assertEquals(500f,ratios.on(960f,1000f).top,0f)
        assertEquals(1500f,MarginRatios(1.5f).on(1000f,800f).left,0f)
        for (v in listOf(-.01f,1.5001f,Float.POSITIVE_INFINITY,Float.NaN))
            assertTrue(runCatching { MarginRatios(v).on(100f,100f) }.isFailure)
        assertTrue(runCatching { ratios.on(90000f,100f) }.isFailure)
    }
}
