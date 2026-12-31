package com.inkslate.notes

/**
 * Owned by one activity. A replaced/detached AndroidView cannot clear its successor's binding.
 * The stop barrier snapshots real input before waiting once for the IO queue.
 */
internal class EditorLifecycle {
    private var finishActive: (() -> Unit)? = null
    private var main: InkView? = null
    private var dock: InkView? = null
    private var finishDock: (() -> Unit)? = null
    fun bind(view: InkView,lower: Boolean,finish: () -> Unit) {
        if (lower) { dock = view; finishDock = finish }
        else { main = view; attach(finish) }
    }
    fun unbind(view: InkView) {
        if (dock === view) { dock = null; finishDock = null }
        if (main === view) main = null
    }
    val writing get() = main?.penDown == true || dock?.penDown == true
    fun peer(view: InkView): InkView? = when (view) {
        main -> dock
        dock -> main
        else -> null
    }
    fun attach(finish: () -> Unit) { finishActive = finish }
    fun detach(finish: () -> Unit) {
        if (finishActive === finish) finishActive = null
    }
    fun finishInput() {
        try { finishDock?.invoke() }
        finally { finishActive?.invoke() }
    }
    fun releaseWindows() {
        main?.releaseWindows()
        dock?.releaseWindows()
    }
    fun replanPdf() {
        main?.replanPdf()
        dock?.replanPdf()
    }
    fun pageChanged(id: String) {
        main?.pageChanged(id)
        dock?.pageChanged(id)
    }
    fun excerptsChanged() {
        main?.excerptsChanged()
        dock?.excerptsChanged()
    }
    fun stopMotion() {
        main?.stopMotion()
        dock?.stopMotion()
    }
    fun resetViewport() {
        finishInput()
        main?.resetViewport()
    }
    fun stop(flush: () -> Unit) {
        try {
            finishInput()
        } finally {
            flush()
        }
    }
}
