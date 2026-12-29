package com.inkslate.notes

/**
 * One touch stream spans ACTION_DOWN through its final UP/CANCEL. A rejected stream must
 * never become a new drag halfway through it. Times are MotionEvent uptime milliseconds.
 */
internal class PalmGuard(density: Float) {
    private val palmMajor = 120f * density
    var hoverActive = false
        private set
    var lastStylusTimeMs: Long? = null
        private set
    var penId: Int? = null
        private set
    private var blocked = true

    private fun seen(timeMs: Long) {
        lastStylusTimeMs = maxOf(lastStylusTimeMs ?: timeMs,timeMs)
        blocked = true
    }

    fun hover(active: Boolean,timeMs: Long) {
        hoverActive = active
        seen(timeMs)
    }

    fun penDown(id: Int,timeMs: Long) {
        penId = id
        hoverActive = false
        seen(timeMs)
    }

    enum class PenAction { SAMPLE, FINISH, CANCEL }

    fun penEvent(timeMs: Long,penIndex: Int,actionIndex: Int,up: Boolean,cancelled: Boolean): PenAction {
        seen(timeMs)
        val action = when {
            penIndex < 0 || cancelled && penIndex == actionIndex -> PenAction.CANCEL
            up && penIndex == actionIndex -> PenAction.FINISH
            else -> PenAction.SAMPLE
        }
        if (action != PenAction.SAMPLE) penId = null
        return action
    }

    fun allowTouch(first: Boolean,timeMs: Long,major: Float,cancelled: Boolean): Boolean {
        if (first) blocked = false
        val coolingDown = lastStylusTimeMs?.let { timeMs - it < 350L } ?: false
        if (cancelled || major > palmMajor || penId != null || hoverActive || coolingDown) blocked = true
        return !blocked
    }

    fun cancel(timeMs: Long,windowLost: Boolean = false) {
        if (penId != null || windowLost && hoverActive) seen(timeMs)
        if (windowLost) hoverActive = false
        penId = null
        blocked = true
    }
}
