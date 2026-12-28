package com.inkslate.canvas

import kotlin.math.*
import kotlin.test.*

class SweepTest {
    private fun stroke(row: Int,type: BrushType = BrushType.BALLPOINT) = StrokeElement(
        "stroke$row",type,0xff384041.toInt(),2f,.64f,
        (0..40).map { i -> StrokePoint(i*2.5f,row*6f,.2f+i/60f,i*.01f,-i*.02f,i*5L) },
        row
    )
    @Test fun longSweepCrossesEveryStrokeAndIsOneEdit() {
        val original = PageScene("stress",120f,18000f,List(3000) { stroke(it) })
        val codec = PageCodec.encode(original)
        assertEquals(original,PageCodec.decode(codec))
        val session = DocumentPaneSession("notes",original)
        val gesture = (0..600).map { Vec2(50f,it*30f) }
        session.erase(gesture,4f,EraseMode.PRECISION_SPLIT)
        assertEquals(6000,session.scene.elements.size)
        for (i in 0 until 3000) {
            val first = session.scene.elements[i*2] as StrokeElement
            val second = session.scene.elements[i*2+1] as StrokeElement
            assertEquals(45f,first.points.last().x,.001f)
            assertEquals(55f,second.points.first().x,.001f)
        }
        assertTrue(session.visible(Bounds(49f,0f,51f,18000f)).isEmpty())
        session.undo()
        assertEquals(original,session.scene)
        assertFalse(session.history.canUndo)
        session.redo()
        assertEquals(6000,session.scene.elements.size)
    }
    @Test fun subdivisionOfTheSameCapsuleHasIdenticalCuts() {
        val source = stroke(1)
        for (i in 0..12) {
            val start = Vec2(i*7f,-70f)
            val end = Vec2(100f-i*3f,95f)
            val sparse = listOf(start,end)
            val dense = (0..120).map { start+(end-start)*(it/120f) }
            val a = Eraser.erase(source,sparse,3f,EraseMode.PRECISION_SPLIT)
            val b = Eraser.erase(source,dense,3f,EraseMode.PRECISION_SPLIT)
            assertEquals(a.size,b.size)
            a.zip(b).forEach { (left,right) ->
                assertEquals(left.points.first().x,right.points.first().x,.001f)
                assertEquals(left.points.last().x,right.points.last().x,.001f)
            }
        }
    }
    @Test fun repeatedSamplesPreserveBrushAndDoNotLeaveZeroLengthFragments() {
        for (type in BrushType.entries.take(3)) {
            val source = stroke(0,type)
            val repeated = source.copy(points=source.points.flatMap { listOf(it,it) })
            val gesture = List(80) { Vec2(50f,0f) }
            val result = Eraser.erase(repeated,gesture,4f,EraseMode.PRECISION_SPLIT)
            assertEquals(2,result.size)
            result.forEach { part ->
                assertEquals(source.copy(id=part.id,points=part.points),part)
                assertTrue(part.points.zipWithNext().all { (a,b) -> a.pos != b.pos && a.timestampMs <= b.timestampMs })
            }
        }
    }
    @Test fun deletingAndRedoingNonContiguousSelectionKeepsPageOrder() {
        val original = PageScene("p",120f,80f,List(6) { stroke(it) })
        val session = DocumentPaneSession("d",original)
        val polygon = listOf(Vec2(-10f,-5f),Vec2(20f,-5f),Vec2(20f,2f),Vec2(-4f,2f),
            Vec2(-4f,10f),Vec2(20f,10f),Vec2(20f,14f),Vec2(-10f,14f))
        session.lasso(polygon)
        assertEquals(setOf("stroke0","stroke2"),session.selected)
        session.deleteSelection()
        val after = session.scene
        assertEquals(listOf(1,3,4,5),after.elements.map { it.zIndex })
        session.undo()
        assertEquals(original,session.scene)
        session.redo()
        assertEquals(after,session.scene)
    }
}
