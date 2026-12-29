package com.inkslate.notes

/**
 * Owned by one activity. A replaced/detached AndroidView cannot clear its successor's binding.
 * The stop barrier snapshots real input before waiting once for the IO queue.
 */
internal class EditorLifecycle {
    private var finishActive: (() -> Unit)? = null
    fun attach(finish: () -> Unit) { finishActive = finish }
    fun detach(finish: () -> Unit) {
        if (finishActive === finish) finishActive = null
    }
    fun finishInput() { finishActive?.invoke() }
    fun stop(flush: () -> Unit) {
        try {
            finishInput()
        } finally {
            flush()
        }
    }
}
