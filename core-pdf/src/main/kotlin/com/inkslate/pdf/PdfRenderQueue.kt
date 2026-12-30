package com.inkslate.pdf

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal enum class PdfPriority { VISIBLE, DETAIL, PREFETCH, BACKGROUND }

/** Register before dispatching IO. A native call in progress cannot be interrupted.
 * At the next boundary even older mutex waiters must yield to higher ranks. */
internal class PdfRenderQueue {
    private val lock = Mutex()
    private val pending = MutableStateFlow(IntArray(PdfPriority.entries.size))

    private fun change(priority: PdfPriority, delta: Int) {
        pending.update { counts -> counts.copyOf().also { it[priority.ordinal] += delta } }
    }

    suspend fun <T> batch(priority: PdfPriority, block: suspend () -> T): T {
        change(priority, 1)
        try { return block() }
        finally { change(priority, -1) }
    }

    private fun IntArray.blocks(priority: PdfPriority) = (0 until priority.ordinal).any { this[it] > 0 }

    fun hasHigher(priority: PdfPriority) = pending.value.blocks(priority)

    suspend fun awaitTurn(priority: PdfPriority) {
        if (hasHigher(priority)) pending.first { !it.blocks(priority) }
        currentCoroutineContext().ensureActive()
    }

    suspend fun <T> page(priority: PdfPriority, draw: suspend () -> T): T {
        while (true) {
            awaitTurn(priority)
            lock.withLock {
                currentCoroutineContext().ensureActive()
                if (!hasHigher(priority)) return draw()
            }
        }
    }
}
