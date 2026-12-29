package com.inkslate.notes

import com.inkslate.canvas.*
import org.junit.Assert.*
import org.junit.Test

class MixedLayoutTest {
    private val sizes = listOf(Vec2(600f, 800f), Vec2(800f, 400f), Vec2(600f, 1100f))
    private val strip = PageStrip(sizes)
    private fun layout(i: Int) = PageLayout(Vec2(620f, 600f), sizes[i], 10f, true, 2, strip)
    private val zero = Vec2(0f, 0f)

    @Test fun mixedPageOffsetsAndHitCoordinatesStayContinuous() {
        val first = layout(0)
        val view = first.fit(0)
        val next = first.relative(0, 1, view)
        assertEquals(Vec2(-90f, 820f), next.offset)
        assertEquals(1230f, first.relative(0, 2, view).offset.y, .001f)
        val (anchor, moved) = first.navigate(0, view, zero, Vec2(0f, -800f), 1f)
        assertEquals(1, anchor)
        assertEquals(next.pan(Vec2(0f, -800f)), moved)
        assertEquals(Vec2(400f, 80f), moved.world(Vec2(310f, 100f)))
        assertEquals(430f, layout(1).relative(1, 2, moved).offset.y, .001f)
    }

    @Test fun largeScrollClampsAtActualLastHeight() {
        val first = layout(0)
        val (i, end) = first.navigate(0, first.fit(0), zero, Vec2(0f, -9999f), 1f)
        assertEquals(2, i)
        assertEquals(590f, end.screen(sizes[2]).y, .001f)
        assertEquals(0 to first.fit(0), layout(2).navigate(2, end, zero, Vec2(0f, 9999f), 1f))
    }
}
