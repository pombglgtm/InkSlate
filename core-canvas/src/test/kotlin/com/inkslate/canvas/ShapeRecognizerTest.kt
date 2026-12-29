package com.inkslate.canvas

import kotlin.math.*
import kotlin.test.*

class ShapeRecognizerTest {
    private val center = Vec2(-120f, 440f)

    private fun sample(vararg corners: Vec2): List<Vec2> = corners.toList().zipWithNext().flatMap { (a,b) ->
        val count = ((b-a).length() / 3).roundToInt().coerceAtLeast(2)
        List(count) { i -> a+(b-a)*(i.toFloat()/count) }
    } + corners.last()

    private fun recognize(points: List<Vec2>, expected: ShapeKind): ShapeGeometry {
        val found = assertNotNull(ShapeRecognizer.recognize(points, 1f), "missed $expected")
        assertEquals(expected, found.kind)
        return found
    }

    @Test fun longHeldLinesSnapOnlyWithinSixDegreesOfAnAxisOrDiagonal() {
        for (angle in listOf(0, 45, 90, 135, 180, 225, 270, 315)) {
            val theta = Math.toRadians((angle+4).toDouble()).toFloat()
            val input = List(80) { center + Vec2(2f*it, sin(it*.3f)*1.5f).rotate(theta) }
            val line = recognize(input,ShapeKind.LINE)
            val target = center+Vec2(158f,0f).rotate(Math.toRadians(angle.toDouble()).toFloat())
            assertTrue((target-line.handles.last()).length()<.3f)
        }
        val point = Vec2(120f,30f)
        assertEquals(point,recognize(listOf(Vec2(0f,0f),point),ShapeKind.LINE).handles.last())
        assertNull(ShapeRecognizer.recognize(listOf(center,center+Vec2(8f,1f)),1f))
    }

    @Test fun openHooksAndRetracedArrowHeadsBecomeSymmetricWithoutEatingCurves() {
        val a = Vec2(0f,0f)
        val tip = Vec2(120f,0f)
        val hook = Vec2(88f,-19f)
        for (angle in listOf(-2f,.1f,1.2f)) {
            for (path in listOf(sample(a,tip,hook),sample(a,tip,hook,tip,Vec2(93f,16f)),
                sample(a,tip,hook,Vec2(92f,17f),tip))) {
                val arrow = recognize(path.mapIndexed { i,p -> center+p.rotate(angle)+Vec2(sin(i.toFloat()),0f) },
                    ShapeKind.ARROW)
                val head = arrow.paths()[1]
                assertEquals((head[0]-head[1]).length(),(head[2]-head[1]).length(),.002f)
                assertTrue((arrow.handles.last()-(center+tip.rotate(angle))).length() < 4)
            }
        }
        assertNull(ShapeRecognizer.recognize(sample(a,tip,Vec2(24f,55f))))
        assertNull(ShapeRecognizer.recognize(sample(a,tip,Vec2(88f,-2f))))
    }

    @Test fun closedPolygonsWithSmallGapNoiseAndRotationRetainTheirCorners() {
        val box = Bounds(-60f,-30f,60f,30f).corners
        for (angle in listOf(0f,.45f,1.24f)) for (scale in listOf(.55f,3.5f)) {
            for (n in listOf(3,4)) {
                val outline = (box.take(n)+box.first()).map { center+it.rotate(angle)*scale }
                val drawn = sample(*outline.toTypedArray()).dropLast(1).mapIndexed { i,p ->
                    p+Vec2(.52f*sin(i.toFloat()),.4f*cos(i*1.3f))
                }
                val shape = recognize(drawn,if (n==3) ShapeKind.TRIANGLE else ShapeKind.RECTANGLE)
                assertEquals(n,shape.handles.size)
                for (p in outline) assertTrue(shape.handles.any { (it-p).length() < 4.5f })
                if (n==4) {
                    val (a,b,c) = shape.handles
                    assertEquals(0f,(a-b).unit().dot((c-b).unit()),.001f)
                    val edited = shape.moveHandle(0,a+Vec2(10f,12f))
                    assertEquals(c,edited.handles[2])
                }
            }
        }
    }

    @Test fun fitRoundOrEllipticContoursByResidualWithRotatedAxes() {
        for (radius in listOf(30f,57f,75f)) for (angle in listOf(-.83f,.42f)) {
            val input = List(99) { i ->
                val t = (2*PI*i/100).toFloat()
                center+Vec2(60f*cos(t),radius*sin(t)).rotate(angle) + Vec2(sin(6*t),cos(7*t))*.6f
            }
            val ellipse = recognize(input, if (radius==57f) ShapeKind.CIRCLE else ShapeKind.ELLIPSE)
            assertTrue((ellipse.nodes[0]-center).length()<2.5f)
            val radii = ellipse.handles.take(2).map { (it-ellipse.nodes[0]).length() }.sorted()
            if (radius == 57f) assertEquals(radii[0],radii[1],.002f)
            else {
                assertEquals(min(radius,60f),radii[0],1.7f)
                assertEquals(max(radius,60f),radii[1],1.7f)
                assertTrue(ellipse.handles.any { (it-(center+Vec2(60f,0f).rotate(angle))).length() < 3 })
            }
        }
    }

    @Test fun tapsLettersOpenLoopsAndScribblesKeepTheOriginalInk() {
        val origin = Vec2(0f,0f)
        val paths = listOf(listOf(center), listOf(origin,Vec2(15f,1f)),
            sample(origin,Vec2(55f,10f),Vec2(14f,68f),Vec2(20f,-8f),Vec2(95f,54f)),
            sample(origin,Vec2(33f,58f),Vec2(76f,36f),Vec2(100f,74f),Vec2(130f,-18f)),
            List(120){ Vec2(it.toFloat(),25f*sin(it*.15f)) },
            List(90){ Vec2(42f*cos(it*.055f),35f*sin(it*.055f)) },
            List(180){ Vec2(42f*cos(it*.07f),35f*sin(it*.07f)) },
            sample(origin,Vec2(100f,0f),Vec2(135f,50f),Vec2(35f,50f),origin))
        for ((i,path) in paths.withIndex()) assertNull(ShapeRecognizer.recognize(path),"path $i")
    }
}
