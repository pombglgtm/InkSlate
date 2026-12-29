package com.inkslate.notes

/** Only a frame actually submitted to the renderer consumes an update. */
internal class FrameInvalidation {
    private var lastRevision: Int? = null
    private var lastDark = false
    var pendingRedraw = false
        private set

    fun request(revision: Int,dark: Boolean,drawing: Boolean): Boolean {
        if (lastRevision != revision || lastDark != dark) pendingRedraw = true
        return pendingRedraw && !drawing
    }

    fun invalidate() { pendingRedraw = true }

    fun submitted(revision: Int,dark: Boolean) {
        lastRevision = revision
        lastDark = dark
        pendingRedraw = false
    }
}
