package com.inkslate.notes

import com.inkslate.canvas.*
import java.util.Collections
import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

class FrontGeometryTest {
    private val tr = ViewportTransform(1.375f,Vec2(17.2f,-10.8f))
    private val geometry = FrontGeometry().apply { begin(1) }
    private val fountain = InkStyle(Preset(width=11f),1f)
    private val highlight = InkStyle(Preset(BrushType.HIGHLIGHTER,width=24f),.38f)
    private val eraser = InkStyle(Preset(BrushType.BALLPOINT,width=42f),.32f)

    private fun p(x: Number,y: Number,i: Int) = StrokePoint(x.toFloat(),y.toFloat(),
        (i%12+1)*.1f,(i%6)*.26f,-.25f,10L*i)
    private val batches = mutableMapOf<Long,SampleBatch>()
    private fun packet(batch: List<StrokePoint>,prediction: StrokePoint? = null,
                       style: InkStyle = fountain,id: Long = 1): Segment {
        val current = SampleBatch(batch,batches[id])
        batches[id] = current
        return Segment(id,tr,4000f,5000f,Preview.Trace(style,current,prediction),false)
    }

    private fun assertCovers(box: Bounds,points: Iterable<Vec2>) {
        for (point in points) assertTrue("$point outside $box",point in box)
    }

    /** Compare both rails and caps exactly, including the tangents at clipped interior joins. */
    private fun assertMatchesWholeStroke(plan: FrontPlan,raw: List<StrokePoint>) {
        val all = Brush.smooth(raw)
        val n = all.size
        val full = Brush.ribbon(fountain.pen.width,Brush.Part(all))
        assertEquals(all.last(),plan.parts.last().samples.last())
        for (part in plan.parts) {
            val start = Collections.indexOfSubList(all,part.samples)
            assertTrue("part was not found at n=${raw.size}",start >= 0)
            val end = start+part.samples.size
            assertEquals(all.getOrNull(start-1),part.before)
            assertEquals(all.getOrNull(end),part.after)
            val expected = buildList {
                addAll(full.subList(start,end))
                if (end == n) addAll(full.subList(n,n+7))
                addAll(full.subList(2*n+7-end,2*n+7-start))
                if (start == 0) addAll(full.takeLast(7))
            }
            assertEquals(expected,Brush.ribbon(fountain.pen.width,part))
        }
    }

    @Test fun frontAndCommittedShapesReplaceEachStationaryDotWithOnePath() {
        for ((i,style) in listOf(highlight,eraser,fountain).withIndex()) {
            val id = 20L+i
            geometry.begin(id)
            val still = listOf(p(20,20,0),p(20,20,1))
            val start = checkNotNull(geometry.plan(packet(still,style=style,id=id)))
            val dot = style.pen.path(start.parts.single()) as InkPath.Dot
            assertEquals(still.first().pos,dot.center)
            assertEquals(Brush.width(style.pen.brush,style.pen.width,still.first())/2,dot.radius,0f)
            val corner = listOf(p(70,20,2),p(70,90,3),p(40,30,4))
            val move = checkNotNull(geometry.plan(packet(corner,style=style,id=id)))
            assertCovers(move.dirty,Bounds.of(listOf(dot.center)).expand(dot.radius).corners)
            val shape = style.pen.path(move.parts.single()) as InkPath.Line
            assertEquals(style.pen.path(Brush.part(still+corner)),shape)
            assertEquals(style.pen.brush == BrushType.FOUNTAIN_PEN,shape.closed)
        }
    }

    @Test fun dotThenSharpTurnsAndReversalsMatchFullRibbonAtEverySample() {
        val raw = mutableListOf<StrokePoint>()
        var last = emptySet<Vec2>()
        val points = listOf(0 to 0,0 to 0,15 to 0,52 to 0,15 to 0,15 to 40,15 to 0,0 to 0,0 to 15)
        repeat(130) { i ->
            val (x,y) = points[i%points.size]
            val point = p(x+i/9*20,y+40,i)
            raw.add(point)
            val preview = if (i%4 == 1) p(point.x-19,80,i+1) else null
            val frame = checkNotNull(geometry.plan(packet(listOf(point),preview)))
            val displayed = if (preview == null) raw else raw+preview
            assertMatchesWholeStroke(frame,displayed)
            val now = Brush.ribbon(fountain.pen.width,Brush.part(displayed)).toSet()
            // Old tail/prediction pixels and every changed rail are inside the redraw.
            assertCovers(frame.dirty,last-now)
            assertCovers(frame.dirty,now-last)
            last = now
        }
    }

    @Test fun previousPredictionIsClearedOnceEvenWithoutAnotherRealPoint() {
        val real = List(45) { i -> p(18*i,80,i) }
        val wrong = p(820,165,45)
        val prior = checkNotNull(geometry.plan(packet(real,wrong)))
        assertMatchesWholeStroke(prior,real+wrong)
        val corrected = p(800,22,46)
        val next = checkNotNull(geometry.plan(packet(emptyList(),corrected)))
        assertMatchesWholeStroke(next,real+corrected)
        assertCovers(next.dirty,listOf(wrong.pos,corrected.pos))
        val final = checkNotNull(geometry.plan(packet(emptyList())))
        assertMatchesWholeStroke(final,real)
        assertTrue(corrected.pos in final.dirty)
        assertFalse(wrong.pos in final.dirty)
        assertTrue(final.parts.none { wrong in it.samples || corrected in it.samples })
    }

    @Test fun translucentDotCornerFoldAndForecastUseOneContinuousUnlayeredPath() {
        for ((n,style) in listOf(highlight,eraser,InkStyle(Preset(color=0x73112233),1f)).withIndex()) {
            val id = 10L+n
            geometry.begin(id)
            val raw = mutableListOf<StrokePoint>()
            var old = emptyList<StrokePoint>()
            repeat(83) { i ->
                val point = p(abs(i%36-18)*17,if (i%36<18) 30 else 170,i)
                raw.add(point)
                val predicted = if (i%3 == 2) p(point.x+12,280,i+1) else null
                val show = if (predicted == null) raw.toList() else raw+predicted
                val frame = checkNotNull(geometry.plan(packet(listOf(point),predicted,style,id)))
                assertEquals(Brush.part(show),frame.parts.single())
                assertNull(frame.selection)
                for (pt in old+show) {
                    assertCovers(frame.dirty,Bounds.of(listOf(pt.pos)).expand(style.pen.width*.5f + 2f/tr.scale).corners)
                }
                old = show
            }
        }
    }

    @Test fun longBatchSealsOnlyRealSamplesAndKeepsFollowingWorkLocal() {
        val raw = List(2000) { p(10*it,850,it) }
        val full = checkNotNull(geometry.plan(packet(raw,p(20002,880,2000))))
        assertEquals(Brush.part(raw+p(20002,880,2000)),full.parts.single())
        val tip = p(20000,842,2001)
        val next = checkNotNull(geometry.plan(packet(listOf(tip))))
        assertTrue(next.dirty.l > 19700f)
        assertTrue(next.parts.sumOf { it.samples.size } < 150)
        assertMatchesWholeStroke(next,raw+tip)
    }

    @Test fun clippingRestoresStableInkAtASelfIntersection() {
        val first = List(61) { p(it*10,100,it) }
        val loop = listOf(p(600,450,61),p(70,450,62)) + List(34) { p(70,440-10*it,63+it) }
        val real = first+loop
        checkNotNull(geometry.plan(packet(real)))
        val crossing = p(70,87,97)
        val frame = checkNotNull(geometry.plan(packet(listOf(crossing))))
        assertTrue(Vec2(70f,100f) in frame.dirty)
        assertTrue(frame.parts.size >= 2)
        assertTrue(frame.parts.first().samples.any { it.x in 60f..80f && it.y == 100f })
        assertMatchesWholeStroke(frame,real+crossing)
    }

    @Test fun cancelledAndLatePacketsCannotPolluteTheNextFrame() {
        val initial = packet(listOf(p(0,0,1)),p(12,80,2))
        assertNotNull(geometry.plan(initial))
        geometry.end()
        assertNull(geometry.plan(initial))
        geometry.begin(2)
        assertNull(geometry.plan(initial))
        val next = p(500,500,3)
        val frame = checkNotNull(geometry.plan(packet(listOf(next),id=2)))
        assertEquals(listOf(next),frame.parts.single().samples)
        assertFalse(Vec2(0f,0f) in frame.dirty)
        geometry.end()
        geometry.dropFinished()
        assertNull(geometry.plan(packet(listOf(next),id=2)))
    }
}
