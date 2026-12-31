package com.inkslate.canvas

import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

class ScribbleDetectorTest {
    private fun samples(points: List<Vec2>, ms: Long = 45L) = points.mapIndexed { i,p ->
        StrokePoint(p.x,p.y,.5f,0f,0f,i*ms)
    }
    private fun path(vararg xy: Int) = xy.toList().chunked(2).map { Vec2(it[0].toFloat(),it[1].toFloat()) }
    private val strokes = path(10,60, 92,65, 12,70, 93,67, 10,64)

    @Test fun narrowLettersAdvanceAcrossTheWritingLineAndCannotRemoveUnderlyingInk() {
        val letters = listOf(path(0,0, 3,36, 6,0, 9,36, 12,0),path(0,0, 5,60, 10,1, 15,58, 20,0))
        for (letter in letters) for (angle in 0 until 360 step 15) for (unit in listOf(.25f,1f,4f)) {
            val raw = samples(letter.map { it.rotate(Math.toRadians(angle.toDouble()).toFloat())*unit })
            val dot = StrokeElement("dot",BrushType.BALLPOINT,-1,4f,1f,listOf(raw[2]),0)
            val pane = DocumentPaneSession("book",PageScene("p",200f,200f,listOf(dot)))
            assertFalse("angle=$angle unit=$unit",pane.eraseScribble(raw,unit,2f))
            assertEquals(dot,pane.element("dot"))
            assertFalse(pane.history.canUndo)
        }
    }

    @Test fun shortLiftTailDoesNotInvalidateFourPasses() {
        assertTrue(ScribbleDetector.recognizes(samples(strokes+Vec2(24f,64f)),1f))
        val withTail = samples(strokes+Vec2(24f,56f))
        assertEquals(samples(strokes),ScribbleDetector.recognizedPath(withTail,1f))
        val dot = StrokeElement("tail",BrushType.BALLPOINT,-1,1f,1f,listOf(withTail.last()),0)
        val pane = DocumentPaneSession("book",PageScene("p",200f,200f,listOf(dot)))
        assertFalse(pane.eraseScribble(withTail,1f,1f))
        assertEquals(dot,pane.element("tail"))
        assertFalse(ScribbleDetector.recognizes(samples(strokes+Vec2(39f,64f)),1f))
        assertFalse(ScribbleDetector.recognizes(samples(strokes.dropLast(1)+Vec2(80f,67f)),1f))
    }

    @Test fun threeFullReversalsInAnyDirectionSurviveJitterButTwoOrSlowPassesDoNot() {
        for (turn in 0 until 360 step 15) for (unit in listOf(.25f,1f,4f)) {
            val points = samples(strokes.map { it.rotate(Math.toRadians(turn.toDouble()).toFloat())*unit })
            assertTrue("angle $turn",ScribbleDetector.recognizes(points,unit))
            assertFalse(ScribbleDetector.recognizes(points.dropLast(1),unit))
        }
        val jitter = strokes.flatMap { listOf(it,it+Vec2(.3f,1f),it-Vec2(.4f,1f)) }
        assertTrue(ScribbleDetector.recognizes(samples(jitter,10),1f))
        assertFalse(ScribbleDetector.recognizes(samples(strokes,360),1f))
        assertFalse(ScribbleDetector.recognizes(samples(strokes,0),1f))
        assertFalse(ScribbleDetector.recognizes(samples(strokes.map { it*.08f }),1f))
        assertFalse(ScribbleDetector.recognizes(samples(strokes,50).mapIndexed { i,p ->
            if (i>1) p.copy(timestampMs=p.timestampMs+230) else p
        },1f))
    }

    @Test fun cursiveLettersAndClosedShapesAreNeverAnEraseEvenWhenWrittenQuicklyOverInk() {
        val forms = mapOf(
            "乙" to path(4,4, 49,4, 19,29, 4,54, 8,63, 24,65, 55,65, 58,54),
            "乃" to path(0,0, 43,0, 33,23, 55,23, 47,62, 37,54, 27,6, 16,40, 0,59),
            "之" to path(22,0, 34,8, 7,19, 51,17, 20,45, 1,55, 17,47, 40,60, 66,61),
            "书" to path(4,12, 39,12, 36,32, 0,32, 51,32, 48,54, 40,49, 23,0, 23,65),
            "m" to path(0,34, 1,0, 0,26, 12,2, 18,0, 21,7, 21,32, 29,2, 35,0, 40,34),
            "w" to path(0,0, 12,33, 24,2, 36,33, 48,0),
            "minimum" to List(32) { Vec2(it*6f,if (it%2==0) 0f else 34f) },
            "zzz" to path(0,0, 22,0, 0,30, 22,30, 30,0, 52,0, 30,30, 52,30, 60,0, 82,0, 60,30, 82,30),
            "circle" to List(49) { Vec2(54f,0f).rotate((it*PI/24).toFloat()) },
            "triangle" to path(1,1, 44,65, 85,1, 1,1),
            "diamond" to path(0,30, 45,0, 90,30, 45,60, 0,30),
            "square" to path(0,0, 70,0, 70,70, 0,70, 0,0),
            "parallel" to path(0,0, 100,0, 100,21, 0,21, 0,42, 100,42, 100,63, 0,63),
            "loops" to List(37) { Vec2(it*3f,0f)+Vec2(14f,0f).rotate((it*PI/6).toFloat()) }
        )
        for ((name,form) in forms) for (size in listOf(.5f,1f,2f)) {
            val gesture = samples(form.map { it*size },12)
            val under = StrokeElement("under",BrushType.BALLPOINT,-1,3f,1f,listOf(gesture.first()),0)
            val pane = DocumentPaneSession("book",PageScene("p",200f,200f,listOf(under)))
            assertFalse(name,ScribbleDetector.recognizes(gesture,1f))
            assertFalse(name,pane.eraseScribble(gesture,1f,4f))
            assertEquals(under,pane.element("under"))
            assertFalse(pane.history.canUndo)
        }
        println("Negative handwriting/geometry samples = "+forms.size*3)
    }

    @Test fun crossingTestUsesSegmentsAndOutlinesAndDirtyAndIndexAreAtomic() {
        val box = Bounds(0f,0f,120f,120f)
        val safe = listOf<SceneElement>(
            ShapeElement("hollow",box,-1,1),
            TextElement("text",box,-1,2,"keep"),
            ExcerptCardElement("card",box,-1,3,"e"),
            ImageElement("image",box,-1,4,"keep.png"),
            // Its enclosing rectangle overlaps the gesture, its three sides do not.
            StrokeElement("miss",BrushType.BALLPOINT,-1,2f,1f,samples(path(5,30, 5,90, 99,90, 99,30)),5))
        val hit = listOf(
            StrokeElement("stroke",BrushType.FOUNTAIN_PEN,-1,2f,1f,samples(path(34,2, 34,109)),6),
            ShapeGeometry(ShapeKind.LINE,path(72,10, 65,113)).element("shape",Preset(),1f,7))
        val full = PageScene("p",500f,300f,safe+hit)
        val changes = mutableListOf<PageScene>()
        val pane = DocumentPaneSession("book",full,dirty={ changes.add(it) })
        pane.tools = PenBox(highlighterOnly=true)
        assertTrue(pane.eraseScribble(samples(strokes),1f,20f))
        assertEquals(safe,pane.scene.elements)
        assertEquals(safe,pane.visible(box))
        assertEquals(listOf(pane.scene),changes)
        assertFalse(pane.eraseScribble(samples(strokes),1f,20f))
        assertEquals(1,changes.size)
        pane.undo()
        assertEquals(full,pane.scene)
        assertEquals(full.elements,pane.visible(box))
        assertFalse(pane.history.canUndo)
        pane.redo()
        assertEquals(safe,pane.scene.elements)
        assertEquals(3,changes.size)
    }
}
