package com.inkslate.notes

import android.net.Uri
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.inkslate.canvas.*
import com.inkslate.pdf.*
import com.inkslate.storage.*
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*

internal data class Capture(val document: DocumentEntity,val page: PageEntity,val region: Bounds)

internal suspend fun extractArchivePdf(file: File,rows: List<PageEntity>,consume: suspend (PageEntity,String) -> Unit) {
    val sizes = SourcePdf.inspect(file)
    PdfTiles.validate(file,sizes.size)
    val bySource = rows.associateBy { requireNotNull(it.sourcePdfPageIndex) }
    for ((i,row) in bySource) require(sizes[i].width == row.width && sizes[i].height == row.height)
    SourcePdf.extract(file,bySource.keys.toList()) { i,text -> consume(bySource.getValue(i),text) }
}

/** One activity ViewModel owns the shelf and the lifetime of each open editor. */
internal class Workspace(val home: NotebookModel) {
    private val app = home.host
    private val dao = home.catalog
    private val stores = mutableMapOf<String,ViewModelStore>()
    val tabs = mutableStateMapOf<String,NotebookModel>()
    val order = mutableStateListOf<String>()
    var left by mutableStateOf<String?>(null)
        private set
    var right by mutableStateOf<String?>(null)
        private set
    var active by mutableStateOf<String?>(null)
        private set
    var ratio by mutableFloatStateOf(.5f)
        private set
    var choosing by mutableStateOf(false)
    var capture by mutableStateOf<Capture?>(null)
    var confirmRestore by mutableStateOf<CompletableDeferred<Boolean>?>(null)
        private set
    val current get() = active?.let { tabs[it] }
    val visible get() = listOfNotNull(left,right).mapNotNull { tabs[it] }
    val paired get() = right != null
    val locked get() = home.busy || tabs.values.any { it.busy && it.progress != null }
    var searchWarning by mutableStateOf<String?>(null)
        private set
    private val reconciled = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val archive = LibraryBackup(app.filesDir,app.library,app.store,::extractArchivePdf)

    init { home.desk = this }
    fun resize(value: Float) { ratio = value.coerceIn(.25f,.75f) }

    fun focus(model: NotebookModel) {
        val id = model.book?.id ?: return
        if (active == id || model !in visible || locked) return
        current?.let {
            it.life.finishInput()
            it.savePosition()
            it.rich?.zoom?.close()
            it.rich?.capturing = false
            it.refresh()
        }
        active = id
    }

    private fun arrange(first: String?,second: String?,focus: String?) {
        require(second == null || first != null && first != second)
        require(focus == first || focus == second)
        val full = current?.immersive == true && focus != null
        left = first
        right = second
        active = focus
        val views = visible
        for ((id,model) in tabs) {
            model.dark = home.dark
            model.immersive = full && model in views
            if (id != active) {
                model.rich?.zoom?.close()
                model.rich?.capturing = false
            }
            model.renderers(if (model in views) views.size else 0)
        }
    }

    fun fullscreen(value: Boolean) {
        visible.forEach { it.life.finishInput(); it.immersive=value; it.refresh() }
    }

    private suspend fun editor(doc: DocumentEntity,targetPage: String? = null): NotebookModel {
        val live = checkNotNull(dao.document(doc.id)?.takeUnless { it.isTrashed }) { "文档已移入回收站或被删除" }
        tabs[doc.id]?.let { return it }
        val store = ViewModelStore()
        try {
            val model = ViewModelProvider(store,ViewModelProvider.AndroidViewModelFactory(app))[NotebookModel::class.java]
            model.desk = this
            model.enter(live,targetPage)
            stores[doc.id] = store
            tabs[doc.id] = model
            order.add(doc.id)
            return model
        } catch (e: Throwable) { store.clear(); throw e }
    }

    suspend fun drain() {
        val all = order.mapNotNull { tabs[it] }
        all.forEach { it.life.finishInput() }
        check(all.none { it.busy || it.rich?.draft != null }) { "请先完成当前编辑" }
        check(all.map { it.pendingSave() }.awaitAll().all { it.canNavigate }) { "保存未完成，已保留打开的标签" }
        all.forEach { it.savePosition() }
    }

    fun stop(timeout: Long = 1500L) {
        val all = order.mapNotNull { tabs[it] }
        all.forEach { it.life.finishInput() }
        // Submit every writer before waiting, even if the first IO queue stalls.
        val saves = all.map { it.pendingSave() }
        all.forEach { it.savePosition() }
        val saved = runBlocking { withTimeoutOrNull(timeout) { saves.awaitAll() } }
        if (saved == null) home.message = "仍在后台保存，尚未确认全部写入"
        else if (saved.any { !it.canNavigate }) home.message = "部分笔记保存失败，请返回重试"
    }

    suspend fun show(doc: DocumentEntity,split: Boolean=false,hit: GlobalHit?=null) {
        drain()
        val model = editor(doc,hit?.pageId)
        val id = doc.id
        when {
            id == left || id == right -> arrange(left,right,id)
            split && left != null -> arrange(left,id,id)
            active == right && paired -> arrange(left,id,id)
            else -> arrange(id,right,id)
        }
        if (hit?.pageId != null) model.showHit(hit)
    }

    fun toggle() {
        if (paired) home.action { drain(); arrange(active,null,active) }
        else {
            val other = order.asReversed().firstOrNull { it != active }?.let { tabs[it]?.book }
            if (other == null) choosing = true
            else home.action { show(other,true) }
        }
    }

    fun shelf() = home.action { drain(); arrange(null,null,null) }
    fun closeTab(id: String) = home.action { drain(); discard(listOf(id)) }

    fun discard(ids: List<String>) {
        for (id in ids) {
            tabs.remove(id)
            order.remove(id)
            stores.remove(id)?.clear()
        }
        if (left == null) return
        val first = left?.takeIf(tabs::containsKey) ?: right?.takeIf(tabs::containsKey) ?: order.lastOrNull()
        val second = right?.takeIf { it != first && it in tabs }
        arrange(first,second,active?.takeIf { it in tabs } ?: first)
    }

    fun close() { discard(order.toList()) }

    fun captured(model: NotebookModel,page: PageEntity,bounds: Bounds) {
        val doc = model.book ?: return
        val request = Capture(doc,page,bounds)
        val target = visible.firstOrNull { it !== model && it.book?.type != PDF_DOCUMENT }?.book
        if (target != null) deliver(request,target) else capture = request
    }

    fun createNote(request: Capture?) = home.action {
        val doc = DocumentEntity(UUID.randomUUID().toString(),null,if (request == null) "新笔记" else "摘录笔记",
            "A4",840f,1188f,"BLANK",PAGED_NOTEBOOK)
        dao.create(doc,PageEntity(UUID.randomUUID().toString(),doc.id,0,840f,1188f,"BLANK"))
        if (request == null) show(doc,true) else sendCard(request,doc)
    }

    fun deliver(request: Capture,target: DocumentEntity) = home.action { sendCard(request,target) }

    private suspend fun sendCard(request: Capture,target: DocumentEntity) {
        drain()
        val origin = request.document
        val index = checkNotNull(request.page.sourcePdfPageIndex)
        check(origin.id != target.id && target.type != PDF_DOCUMENT && dao.hasOrigin(origin.id,index))
        val note = editor(target)
        if (note !in visible) arrange(origin.id,target.id,origin.id)
        note.awaitPage()
        val pane = checkNotNull(note.active) { "目标笔记页面不可用" }
        val assets = checkNotNull(note.rich).assets
        val image = try {
            withContext(Dispatchers.IO) {
                val bitmap = capturePdf(File(app.filesDir,"documents/${origin.id}/source.pdf"),index,request.region)
                try { assets.store(bitmap) } finally { bitmap.recycle() }
            }
        } catch (_: OutOfMemoryError) {
            home.message = "内存不足，请缩小框选范围后重试"
            return
        } catch (_: StackOverflowError) {
            home.message = "PDF 页面过于复杂，无法摘录"
            return
        }
        val w = minOf(360f,pane.scene.width*.8f,pane.scene.height*.75f*image.width/image.height)
        val h = w*image.height/image.width+w*.09f
        val pos = pane.center(note.infinite)-Vec2(w,h)*.5f
        val card = ExcerptCardElement(UUID.randomUUID().toString(),pane.place(pos,w,h,note.infinite),
            -1,pane.nextLayer(),UUID.randomUUID().toString(),assetName=image.name,sourceTitle=origin.title,
            sourceDocId=origin.id,sourcePageIndex=index,normalizedRect=request.region,createdAt=System.currentTimeMillis())
        pane.add(card)
        note.selectElement(pane,card.id)
        check(note.canNavigate()) { "摘录未写入，请重试保存" }
        home.message = "已摘录至 ${target.title} · 第 ${note.index+1} 页"
    }

    suspend fun openCard(link: ExcerptLinkEntity,target: DocumentEntity) {
        drain()
        check(dao.link(link.excerptId) == link) { "摘录已移除" }
        val note = editor(target,link.targetPageId)
        if (note in visible) arrange(left,right,target.id)
        else arrange(link.sourceDocId,target.id,target.id)
        note.showHit(GlobalHit(target.id,target.title,"摘录","",link.targetPageId,null,null))
        note.awaitPage()
        val pane = checkNotNull(note.active)
        val item = checkNotNull(pane.scene.cards.find { it.excerptId == link.excerptId }) { "摘录已移除" }
        note.selectElement(pane,item.id)
        note.rich?.focusCard = item
        note.refresh()
    }

    fun follow(note: NotebookModel,card: ExcerptCardElement) = home.action {
        drain()
        val link = dao.link(card.excerptId) ?: error("原 PDF 或原页已删除，仍可查看摘录图片")
        val source = dao.document(link.sourceDocId) ?: error("原 PDF 已删除")
        check(!source.isTrashed) { "原 PDF 在回收站，请先恢复" }
        check(File(app.filesDir,"documents/${source.id}/source.pdf").isFile) { "原 PDF 文件缺失，仍可查看摘录图片" }
        val rows = dao.pages(source.id)
        val page = rows.plan().logicalIndex(link.sourcePageIndex) ?: error("原 PDF 页面已移除")
        val pdf = editor(source,rows[page].id)
        val target = checkNotNull(note.book).id
        if (source.id == target) arrange(left,right,target)
        else if (pdf in visible) arrange(left,right,source.id)
        else arrange(source.id,target,source.id)
        pdf.reveal(page,link.rect())
    }

    suspend fun search(query: String): List<GlobalHit> = withContext(Dispatchers.IO) {
        val groups = dao.allPages().groupBy { it.documentId }
        var failed = 0
        val epoch = app.store.generation
        for (doc in dao.allDocs().filterNot { it.isTrashed }) {
            ensureActive()
            if (epoch != app.store.generation) throw CancellationException("书库已切换")
            try {
                val rows = groups[doc.id].orEmpty()
                val key = "$epoch/${doc.id}"
                if (key !in reconciled) {
                    app.store.reconcileNotes(doc.id,rows.map { it.id })
                    reconciled.add(key)
                }
                if (doc.type == PDF_DOCUMENT) {
                    val indexed = dao.indexed(doc.id).toSet()
                    val pending = rows.filter { it.sourcePdfPageIndex != null && it.id !in indexed }
                    if (pending.isNotEmpty()) extractArchivePdf(File(app.filesDir,"documents/${doc.id}/source.pdf"),pending) { p,text ->
                        app.store.index(epoch,p,text)
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed++ }
            catch (_: OutOfMemoryError) { failed++ }
            catch (_: StackOverflowError) { failed++ }
        }
        ensureActive()
        searchWarning = if (failed > 0) "$failed 本文档未能完成索引，以下为已有结果" else null
        dao.global(query)
    }

    fun backup(uri: Uri,single: String?) {
        val occupied = home.busy
        if (!occupied) { home.busy = true; home.progress = "正在备份" }
        val job = home.scope.launchExport(app.createdDocument(uri,".zip"),prepare={
            check(!occupied)
            drain()
            val save: suspend (File) -> Unit = { file -> archive.export(file,single) }
            save
        }) { failure ->
            home.message = failure?.message ?: "备份已导出"
            if (!occupied) { home.busy=false; home.progress=null }
        }
        if (!occupied) home.transfer = job
    }

    fun restore(uri: Uri) = home.transfer {
        drain()
        home.progress = "正在校验备份并重建索引"
        withContext(Dispatchers.IO) {
            checkNotNull(app.contentResolver.openInputStream(uri)).use {
                archive.restore(it,true) { type ->
                    withContext(Dispatchers.Main.immediate) {
                        if (type == BackupType.FULL_LIBRARY) {
                            val decision = CompletableDeferred<Boolean>()
                            confirmRestore = decision
                            try {
                                if (!decision.await()) throw CancellationException("取消整库替换")
                            } finally { confirmRestore = null }
                            close()
                            home.folder = null
                        }
                        home.progress = "正在恢复书库"
                    }
                }
            }
        }
        home.message = "恢复完成，搜索索引已重建"
    }
}
