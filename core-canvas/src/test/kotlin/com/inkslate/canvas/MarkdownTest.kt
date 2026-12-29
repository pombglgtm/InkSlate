package com.inkslate.canvas

import kotlin.test.*

class MarkdownTest {
    @Test fun headingEmphasisListsAndTasksRetainSourceLineIds() {
        val source = "# 中文 A\n## B\n### C\n- **粗体** 及 *斜体*\n* item\n\n- [ ] 第一个\n- [X] second\n*unfinished"
        val rows = Markdown.parse(source)
        assertEquals(listOf(1,2,3),rows.take(3).map { it.heading })
        assertTrue(rows[3].bullet && rows[4].bullet)
        assertTrue(rows[3].runs.first().bold)
        assertTrue(rows[3].runs.last().italic)
        assertEquals("粗体 及 斜体",rows[3].runs.joinToString("") { it.text })
        assertEquals(false,rows[6].checked)
        assertEquals(true,rows[7].checked)
        assertEquals("*unfinished",rows[8].runs.single().text)
        val box = TextElement("t",Bounds(0f,0f,200f,240f),-1,0,source)
        val pane = DocumentPaneSession("doc",PageScene("p",600f,900f,listOf(box)))
        pane.updateElement(box.toggle(6))
        val changed = pane.element("t") as TextElement
        assertEquals(source.replace("[ ]","[x]"),changed.markdownText)
        assertEquals(changed,changed.toggle(2))
        pane.undo()
        assertEquals(box,pane.element("t"))
        pane.redo()
        assertEquals(changed,pane.element("t"))
    }

    @Test fun bareTaskMarkersToggleWithoutInventingTrailingText() {
        val source = "- [ ]\r\n- [x]\n* [X]\n- [x]word"
        val box = TextElement("t",Bounds(0f,0f,100f,200f),-1,0,source)
        assertEquals(listOf(false,true,true,null),Markdown.parse(source).map { it.checked })
        assertEquals("- [x]\r\n- [ ]\n* [ ]\n- [x]word",box.toggle(0).toggle(1).toggle(2).markdownText)
    }
}
