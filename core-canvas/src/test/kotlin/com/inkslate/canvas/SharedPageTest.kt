package com.inkslate.canvas

import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class SharedPageTest {
    private val box = Bounds(10f,10f,160f,80f)
    private fun item(index: Int) = TextElement("t$index",box,1,index,"共享 $index")

    @Test fun twoBindingsSerializeTheirEditsOnOnePageAndUndoInTheSameOrder() {
        val writes = mutableListOf<PageScene>()
        val session = DocumentPaneSession("d",PageScene("p",600f,800f)) { writes.add(it) }
        val panes = listOf(session.bind("left"),session.bind("right"))
        assertNotEquals(panes[0].sessionId,panes[1].sessionId)
        val start = CyclicBarrier(2)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val jobs = panes.mapIndexed { side,pane -> pool.submit {
                start.await(5,TimeUnit.SECONDS)
                repeat(40) { pane.add(item(it*2+side)) }
            } }
            jobs.forEach { it.get(10,TimeUnit.SECONDS) }
        } finally { pool.shutdownNow() }
        assertEquals((1..80).toList(),writes.map { it.elements.size })
        assertSame(session.scene,panes[1].scene)
        assertSame(panes[0].history,panes[1].history)
        assertEquals((0..79).map(::item),panes[0].visible(box))
        repeat(80) { panes[it%2].undo() }
        assertTrue(session.visible(box).isEmpty())
        repeat(80) { panes[1-it%2].redo() }
        assertEquals((0..79).map(::item),session.visible(box))
        assertEquals(240,writes.size)
    }

    @Test fun peerChangesInvalidateOrientedHandlesEvenWhenTheIdSurvives() {
        val page = DocumentPaneSession("d",PageScene("p",600f,800f,listOf(item(0))))
        val a = page.bind("a")
        val b = page.bind("b")
        a.selectOnly("t0")
        a.rotateSelectionTo(45f)
        assertNotNull(a.selectionFrame())
        assertNull(b.selectionFrame())
        b.selectOnly("t0")
        b.transform(delta=Vec2(50f,40f))
        assertTrue(a.selected.isEmpty())
        assertNull(a.selectionFrame())
        assertNotNull(b.selectionFrame())
        a.undo()
        assertNull(b.selectionFrame())
        assertEquals(a.element("t0"),b.element("t0"))
    }
}
