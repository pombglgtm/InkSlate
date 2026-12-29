package com.inkslate.notes

internal data class Submission(val id: Long, val commit: Boolean)

/** UI thread. One in-flight transaction, one replaceable scene, and a sticky ink commit. */
internal class FrameInvalidation {
    private var lastRevision: Int? = null
    private var lastDark = false
    private var serial = 0L
    private var flight: Long? = null
    private var commitPending = false
    val ready get() = pendingRedraw && flight == null
    var pendingRedraw = false
        private set

    fun request(revision: Int,dark: Boolean,drawing: Boolean): Boolean {
        if (lastRevision != revision || lastDark != dark) pendingRedraw = true
        return pendingRedraw && !drawing
    }

    fun invalidate(commit: Boolean = false) {
        pendingRedraw = true
        commitPending = commitPending || commit
    }

    fun begin(revision: Int, dark: Boolean): Submission? {
        if (!ready) return null
        val ticket = Submission(++serial, commitPending)
        flight = ticket.id
        commitPending = false
        submitted(revision, dark)
        return ticket
    }

    fun presented(id: Long): Boolean {
        if (flight != id) return false
        flight = null
        return true
    }

    fun replaceSurface() {
        flight = null
        commitPending = false // The new renderer has no old front buffer to commit.
        invalidate()
    }

    fun submitted(revision: Int,dark: Boolean) {
        lastRevision = revision
        lastDark = dark
        pendingRedraw = false
    }
}

internal enum class Recovery { IGNORE, REBUILD, PAUSE }

/** Ignore every callback from a retired renderer, including duplicate error notifications. */
internal class RenderRecovery {
    var generation = 0L
        private set
    private var firstFailure = 0L
    private var failures = 0

    fun restart() {
        generation++
        failures = 0
    }

    fun fail(source: Long, now: Long): Recovery {
        if (source != generation) return Recovery.IGNORE
        generation++
        if (failures == 0 || now - firstFailure >= 10_000L) {
            firstFailure = now
            failures = 0
        }
        return if (++failures <= 2) Recovery.REBUILD else Recovery.PAUSE
    }
}
