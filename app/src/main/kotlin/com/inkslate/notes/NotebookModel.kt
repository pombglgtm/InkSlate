package com.inkslate.notes

import android.app.Application
import android.content.Context
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import com.inkslate.canvas.*
import com.inkslate.storage.*
import java.util.UUID
import kotlinx.coroutines.*

class InkApplication : Application() {
    val library by lazy { Room.databaseBuilder(this,Library::class.java,"library.db").build() }
    val store by lazy { PageFiles(AtomicPageFileStore(filesDir),library.dao()::exists) }
}

class NotebookModel(app: Application) : AndroidViewModel(app) {
    private val host = app as InkApplication
    private val dao = host.library.dao()
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs = host.getSharedPreferences("pens",Context.MODE_PRIVATE)
    private val writer = PageWriter(io,host.store::save) { e ->
        viewModelScope.launch {
            message = if (e is DamagedPageException) e.message else "保存失败，退出前请重试 · ${e.message}"
        }
    }

    val folders = dao.folders()
    val notebooks = dao.notebooks()
    var folder by mutableStateOf<String?>(null)
    var book by mutableStateOf<DocumentEntity?>(null)
        private set
    var pages by mutableStateOf(emptyList<PageEntity>())
        private set
    var index by mutableIntStateOf(0)
        private set
    var message by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false)
        private set
    var continuous by mutableStateOf(true)
        private set
    var dark by mutableStateOf(false)
    var immersive by mutableStateOf(false)
    var revision by mutableIntStateOf(0)
        private set
    var reset by mutableIntStateOf(0)
        private set
    private val sessions = mutableStateMapOf<String,DocumentPaneSession>()
    private val damaged = mutableStateListOf<String>()
    private var loader: Job? = null
    private var tools = PenBox(favorites = prefs.getStringSet("favorites",emptySet()).orEmpty().sorted().mapNotNull {
        runCatching {
            val parts = it.split('|')
            Preset(BrushType.valueOf(parts[0]),parts[1].toInt(),parts[2].toFloat()).quantized()
        }.getOrNull()
    }.distinct())
    val active get() = sessionAt(index)
    fun sessionAt(i: Int) = pages.getOrNull(i)?.let { sessions[it.id] }
    fun isDamaged(i: Int) = pages.getOrNull(i)?.id in damaged
    fun refresh() { revision++ }
    fun flushBlocking(timeoutMs: Long = 1500L): FlushResult {
        val result = writer.flushBlocking(timeoutMs)
        when (result) {
            FlushResult.TIMED_OUT -> message = "保存仍在后台进行，尚未确认写入完成"
            FlushResult.CANCELLED -> message = "等待保存被中断，尚未确认写入完成"
            FlushResult.FAILED -> message = "保存失败，请返回笔记重试"
            FlushResult.DAMAGED_WITH_COPY -> message = "原文件损坏，已另存恢复副本"
            FlushResult.SAVED -> Unit
        }
        return result
    }
    private suspend fun canNavigate() = writer.flushForNavigation().await().canNavigate
    override fun onCleared() {
        writer.flush().invokeOnCompletion { io.cancel() }
    }

    private fun action(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        viewModelScope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { message = "操作未完成 · ${e.message}" }
            finally { busy = false }
        }
    }
    private fun id() = UUID.randomUUID().toString()
    fun newFolder(title: String) = action { dao.insertFolder(FolderEntity(id(),folder,title)) }
    fun rename(id: String,title: String,isFolder: Boolean) = action {
        if (isFolder) dao.renameFolder(id,title) else dao.renameDocument(id,title)
    }
    fun remove(id: String,isFolder: Boolean) = action {
        if (!canNavigate()) return@action
        withContext(Dispatchers.IO + NonCancellable) {
            host.store.deleteDocuments {
                if (isFolder) dao.deleteTree(id) else {
                    dao.deleteDocument(id)
                    listOf(id)
                }
            }
        }
    }
    private fun page(doc: DocumentEntity,number: Int) =
        PageEntity(id(),doc.id,number,doc.width,doc.height,doc.defaultTemplate)
    fun create(title: String,paper: PaperSize,w: Float,h: Float,template: PageTemplate) = action {
        val doc = DocumentEntity(id(),folder,title,paper.name,w,h,template.name)
        dao.create(doc,page(doc,0))
        enter(doc)
    }
    fun open(doc: DocumentEntity) = action { enter(doc) }
    private suspend fun enter(doc: DocumentEntity) {
        pages = dao.pages(doc.id)
        if (pages.isEmpty()) {
            dao.insertPage(page(doc,0))
            pages = dao.pages(doc.id)
        }
        book = doc
        jump(0)
    }
    fun leave() = action {
        if (!canNavigate()) return@action
        loader?.cancel()
        sessions.clear()
        damaged.clear()
        book = null
        pages = emptyList()
        immersive = false
    }
    fun addPage() = action {
        val doc = book ?: return@action
        if (!canNavigate()) return@action
        dao.insertPage(page(doc,pages.last().pageIndex+1))
        pages = dao.pages(doc.id)
        jump(pages.lastIndex)
    }
    fun deletePage() = action {
        val old = pages.getOrNull(index) ?: return@action
        if (pages.size <= 1 || !canNavigate()) return@action
        loader?.cancel()
        var cleanupError: Exception? = null
        withContext(Dispatchers.IO + NonCancellable) {
            try {
                host.store.deletePage(old.documentId,old.id) { dao.removePage(old.documentId,old.id) }
            } catch (e: Exception) {
                if (dao.exists(old.documentId,old.id)) throw e
                cleanupError = e
            }
        }
        sessions.remove(old.id)
        damaged.remove(old.id)
        pages = dao.pages(old.documentId)
        jump(index.coerceAtMost(pages.lastIndex))
        cleanupError?.let { message = "页面已删除，文件清理失败 · ${it.message}" }
    }
    fun template(template: PageTemplate) = action {
        val page = pages[index]
        dao.setTemplate(page.id,template.name)
        pages = pages.map { if (it.id == page.id) it.copy(template=template.name) else it }
        refresh()
    }
    fun toggleLayout() { continuous = !continuous; jump(index) }
    fun jump(i: Int) {
        if (i !in pages.indices) return
        reset++
        focus(i)
    }

    // Keep the current page and two neighbours on either side. Read only after prior writes drain.
    fun focus(i: Int) {
        if (i !in pages.indices) return
        index = i
        active?.tools = tools
        loader?.cancel()
        val window = listOf(i,i-1,i+1,i-2,i+2).mapNotNull { pages.getOrNull(it) }
        loader = viewModelScope.launch {
            if (!canNavigate()) return@launch
            val keep = window.map { it.id }.toSet()
            sessions.keys.toList().filterNot(keep::contains).forEach(sessions::remove)
            for (page in window) {
                if (sessions.containsKey(page.id) || page.id in damaged) continue
                try {
                    val (result,pane) = withContext(Dispatchers.IO) {
                        val read = host.store.read(page.documentId,page.id)
                        val scene = read.scene ?: PageScene(page.id,page.width,page.height)
                        require(scene.width == page.width && scene.height == page.height)
                        read to DocumentPaneSession(page.documentId,scene) { updated ->
                            writer.dirty(page.documentId,updated)
                        }
                    }
                    when (result.status) {
                        LoadStatus.DAMAGED -> { damaged.add(page.id); message = "页面损坏，原件和备份已保留" }
                        LoadStatus.RECOVERED -> message = "已从备份恢复页面"
                        LoadStatus.RESCUED -> message = "原文件损坏，当前显示另存的恢复副本"
                        else -> Unit
                    }
                    if (result.status != LoadStatus.DAMAGED) {
                        pane.tools = tools
                        sessions[page.id] = pane
                    }
                } catch (e: CancellationException) { throw e }
                  catch (e: Exception) { damaged.add(page.id); message = "读取失败 · ${e.message}" }
                refresh()
            }
        }
        refresh()
    }
    fun setTools(requested: PenBox) {
        val next = requested.normalized()
        if (next.favorites != tools.favorites) {
            val encoded = next.favorites.map { "${it.brush}|${it.color}|${it.width}" }.toSet()
            prefs.edit().putStringSet("favorites",encoded).apply()
        }
        tools = next
        sessions.values.forEach { it.tools = next }
        refresh()
    }
    fun edit(change: DocumentPaneSession.() -> Unit) {
        if (!busy) active?.let { it.change(); refresh() }
    }
}
