package com.inkslate.notes

import android.app.ActivityManager
import androidx.compose.runtime.*
import com.inkslate.canvas.DocumentPaneSession
import com.inkslate.canvas.PageScene
import com.inkslate.pdf.PdfMemory
import com.inkslate.storage.*
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged

/** A tab binds one camera to an open document. All membership changes and publication
 * happen on Main. A cancelled camera never owns a shared load or a pending write. */
internal class OpenDocument(
    private val app: InkApplication, initial: DocumentEntity, rows: List<PageEntity>
) {
    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ioJob = SupervisorJob()
    private val io = CoroutineScope(ioJob + Dispatchers.IO)
    private val epoch = app.store.generation
    private val id = initial.id
    var book by mutableStateOf(initial)
    var pages by mutableStateOf(rows)
        private set
    var pageOrder = UUID.randomUUID().toString()
        private set

    fun publish(rows: List<PageEntity>,reordered: Boolean = false) {
        if (reordered) pageOrder = UUID.randomUUID().toString()
        pages = rows
    }
    var changing by mutableStateOf(false)
    private val owners = linkedSetOf<NotebookModel>()
    val panes get() = owners.toList()
    private var visible by mutableStateOf(emptyList<NotebookModel>())
    private var shares = 0
    var pdf by mutableStateOf<PdfSession?>(null)
        private set
    val assets = ImageAssets(app.filesDir,id)
    val images = SceneImages(assets) { failed ->
        for (pane in owners) {
            if (failed) pane.message = "图片未能加载，请选中图片后点重试"
            pane.refresh()
        }
    }
    @Volatile private var fileRevision = app.store.revision(id)
    val writer = PageWriter(io,{ doc,scene -> app.store.save(epoch,doc,scene,fileRevision) }) { issue ->
        main.launch { owners.forEach { it.saveFailed(issue) } }
    }
    var editVersion = 0L
        private set
    val damaged = mutableStateListOf<String>()
    private val loading = mutableMapOf<String,PageLoad>()
    private val windows = mutableMapOf<NotebookModel,Set<String>>()
    val annotations = PageAnnotations(main) {
        val snapshot = pages
        withContext(Dispatchers.IO) {
            app.store.annotatedPages(epoch,id,snapshot.mapTo(hashSetOf()) { it.id })
        }
    }

    var excerpts by mutableStateOf(emptyMap<Int,List<ExcerptDestination>>())
        private set
    val excerptCount get() = excerpts.values.sumOf { it.size }

    init {
        if (initial.type == PDF_DOCUMENT) main.launch {
            app.library.dao().excerpts(id).distinctUntilChanged().collect(::publishExcerpts)
        }
    }

    fun publishExcerpts(entries: List<ExcerptDestination>) {
        val next = entries.groupBy { it.link.sourcePageIndex }
        val previous = excerpts
        if (previous == next) return // Includes a late first query returning no links.
        // Notes and destination titles bind directly to the panel. Only a visible
        // change to the frame list may retire an in-flight resize snapshot.
        val redraw = previous.keys != next.keys || next.any { (index,items) ->
            val old = previous.getValue(index)
            old.size != items.size || items.indices.any { !items[it].link.sameCard(old[it].link) }
        }
        excerpts = next
        if (redraw) owners.forEach { if (it.settings.showExcerptFrames) it.excerptsChanged() }
    }

    fun noteDraft(link: ExcerptLinkEntity) = ExcerptNoteDraft(link,io) { app.store.updateNote(epoch,link,it) }

    fun pendingSave(): Deferred<FlushResult> {
        val ink = writer.flushForNavigation()
        val notes = owners.mapNotNull { it.rich?.noteDraft?.flush() }
        return if (notes.isEmpty()) ink else io.async {
            val result = ink.await()
            if (notes.awaitAll().all { it }) result else FlushResult.FAILED
        }
    }

    /** A structural edit retires old histories, in-flight loads, spatial indexes and
     * selections as one unit. A late callback cannot enqueue edits on their behalf. */
    fun publishEdit(change: PageChange) {
        check(change.documentId == id)
        fileRevision = app.store.revision(id)
        if (change.annotations.isEmpty()) return
        val changed = change.annotations.keys
        changed.forEach { page ->
            loading.remove(page)?.result?.cancel()
            damaged.remove(page)
            annotations.update(page,change.annotations.getValue(page))
        }
        editVersion++
        publish(change.rows)
        owners.forEach { it.reloadEdited(changed) }
    }

    fun attach(pane: NotebookModel) {
        check(owners.add(pane))
    }

    fun detach(pane: NotebookModel) {
        if (!owners.remove(pane)) return
        windows.remove(pane)
        trim()
        pane.life.releaseWindows()
        if (owners.isNotEmpty()) return
        main.cancel()
        images.close()
        pdf?.close()
        pdf = null
        writer.flush().invokeOnCompletion { ioJob.complete() }
    }

    /** Charge memory once per visible document, then partition that budget by camera. */
    fun renderers(books: Int,views: List<NotebookModel>) {
        val next = if (views.isEmpty()) 0 else books
        val changed = visible != views || shares != next
        if (!changed) return updateWindows()
        visible = views
        owners.forEach { it.life.releaseWindows() }
        if (shares != next) {
            shares = next
            images.budget(next)
            pdf?.close()
            pdf = if (next > 0 && book.type == PDF_DOCUMENT) {
                val mb = app.getSystemService(ActivityManager::class.java)?.memoryClass ?: 128
                val memory = PdfMemory(mb/next,Runtime.getRuntime().maxMemory()/next)
                PdfSession(app.library.dao(),File(app.filesDir,"documents/$id/source.pdf"),id,memory,app.store)
            } else null
        }
        updateWindows()
        owners.forEach { it.refresh() }
    }

    val paired get() = visible.size == 2
    fun updateWindows() {
        val dock = paired && visible.any { !it.immersive && it.rich?.zoom?.enabled == true }
        if (pdf?.tiles?.partition(paired,dock) == true) {
            visible.forEach { it.life.releaseWindows() }
            visible.forEach { it.refresh(); it.life.replanPdf() }
        }
    }

    // reduceMemory retires every window at once. Wake the reporting lifecycle and
    // all other bound cameras, including a stationary peer or magnifier.
    fun pdfReduced(origin: EditorLifecycle) {
        visible.forEach { it.refresh() }
        (visible.map { it.life } + origin).distinct().forEach { it.replanPdf() }
    }

    fun retain(pane: NotebookModel,ids: Set<String>) {
        windows[pane] = ids
        trim()
    }

    private fun trim() {
        val keep = windows.values.flatten().toSet()
        for (page in loading.keys - keep) loading.remove(page)?.result?.cancel()
    }

    fun remove(pageId: String) {
        loading.remove(pageId)?.result?.cancel()
        damaged.remove(pageId)
        annotations.update(pageId,false)
    }

    // A neighbouring pane can join an in-flight read. Retired bindings must not
    // enqueue stale edits after the same page has already been loaded again.
    private inner class PageLoad(row: PageEntity) {
        val result = main.async(Dispatchers.IO) {
            val read = app.store.read(id,row.id)
            val scene = read.scene ?: PageScene(row.id,row.totalW,row.totalH)
            require(scene.width == row.totalW && scene.height == row.totalH)
            val session = DocumentPaneSession(id,scene) {
                if (loading[row.id] === this@PageLoad) edited(it)
            }
            read.status to session
        }
    }

    suspend fun load(row: PageEntity): Pair<LoadStatus,DocumentPaneSession> =
        loading.getOrPut(row.id) { PageLoad(row) }.result.await()

    private fun edited(scene: PageScene) {
        writer.dirty(id,scene)
        editVersion++
        annotations.update(scene.pageId,scene.elements.isNotEmpty())
        owners.forEach { it.pageChanged(scene.pageId) }
    }
}

/** Sparse per-document cache. Pending edits (including erases and deletions) win
 * over a disk snapshot that was already in flight. No disk access from a filter. */
internal class PageAnnotations(private val scope: CoroutineScope, private val scan: suspend () -> Set<String>) {
    private val hits = mutableStateMapOf<String,Boolean>()
    private var job: Job? = null
    var ready by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    operator fun contains(pageId: String) = hits[pageId] == true

    fun update(pageId: String,hasElements: Boolean) {
        if (!ready || hasElements) hits[pageId] = hasElements else hits.remove(pageId)
    }

    fun start() {
        if (ready || job?.isActive == true) return
        error = null
        job = scope.launch {
            try {
                val existing = scan()
                ensureActive()
                for (id in existing) if (id !in hits) hits[id] = true
                hits.filterValues { !it }.keys.forEach(hits::remove)
                ready = true
            } catch (e: CancellationException) { throw e }
              catch (e: Exception) { error = e.message ?: "读取批注失败" }
              catch (_: OutOfMemoryError) { error = "内存不足，稍后重试" }
        }
    }
}
