package com.inkslate.notes

import com.inkslate.canvas.*
import java.util.UUID

internal fun NotebookModel.selectElement(pane: DocumentPaneSession,id: String) {
    setTools(pane.tools.copy(tool=Tool.LASSO))
    pane.selectOnly(id)
    refresh()
}

internal fun NotebookModel.beginText(pane: DocumentPaneSession,point: Vec2,existing: TextElement? = null) {
    if (busy || pane.documentId != book?.id || sessionAt(pages.indexOfFirst { it.id==pane.pageId }) !== pane) return
    if (existing != null && pane.element(existing.id) !== existing) return
    val target = rich ?: return
    target.placingText = false
    val w = if (infinite) 320f else minOf(320f,pane.scene.width)
    val h = if (infinite) 180f else minOf(180f,pane.scene.height)
    val item = existing ?: TextElement(UUID.randomUUID().toString(),pane.place(point,w,h,infinite),
        pane.tools.preset.color,pane.nextLayer(),"")
    target.draft = TextDraft(pane.pageId,item,existing)
}

internal fun NotebookModel.saveText(item: TextElement) {
    val current = rich ?: return
    val draft = current.draft ?: return
    if (busy || draft.element.id != item.id || item.markdownText.isBlank() ||
        item.markdownText.length > MAX_TEXT_LENGTH) return
    val pane = sessionAt(pages.indexOfFirst { it.id == draft.pageId })
    if (pane == null || pane.element(item.id) !== draft.original) {
        message = "文本框已更改，请重新打开"
        return
    }
    if (draft.original == null) pane.add(item) else pane.updateElement(item)
    current.draft = null
    selectElement(pane,item.id)
}

internal fun NotebookModel.copySelection(cut: Boolean) {
    val session = rich ?: return
    val pane = active ?: return
    if (busy) return
    session.clipboard = pane.copySelection() ?: return
    if (cut) edit { deleteSelection() }
    message = if (cut) "已剪切，可在本笔记的任一页粘贴" else "已复制，可在本笔记的任一页粘贴"
}

internal fun NotebookModel.paste() {
    val clip = rich?.clipboard ?: return
    if (busy) return
    val pane = active ?: return
    setTools(pane.tools.copy(tool=Tool.LASSO))
    if (pane.paste(clip,pane.center(infinite))) refresh()
}
