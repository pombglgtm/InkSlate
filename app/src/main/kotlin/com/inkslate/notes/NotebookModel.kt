package com.inkslate.notes

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import com.inkslate.canvas.*
import com.inkslate.pdf.*
import com.inkslate.storage.*
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

class InkApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        SourcePdf.initialize(this)
    }
    val library by lazy { Room.databaseBuilder(this,Library::class.java,"library.db")
        .withLibraryMigrations().build().also { db ->
            if (File(filesDir,"restore.journal").exists()) runBlocking(Dispatchers.IO) {
                covers.invalidate(null)
                recoverLibrary(filesDir,db)
            }
        } }
    val templates by lazy { PaperTemplates(filesDir) }
    internal val covers by lazy {
        ShelfCovers({ File(cacheDir,"shelf-v4") },
            recovery={ getSharedPreferences("cover-recovery",MODE_PRIVATE) },render=::renderCover)
    }
    val store by lazy { PageFiles(AtomicPageFileStore(filesDir),library.dao(),covers::invalidate) }

    private suspend fun renderCover(doc: String): android.graphics.Bitmap? {
        val (book,row,scene) = store.firstSheet(doc) ?: return null
        val board = book.type == INFINITE_CANVAS
        val fitted = if (board) InfiniteCanvas.export(scene) else scene
        val content = fitted ?: scene
        val plan = row.planned().copy(width=content.width,height=content.height,
            template=if (fitted == null) PageTemplate.GRID else PageTemplate.valueOf(row.template))
        val source = row.sourcePdfPageIndex?.let { File(filesDir,"documents/$doc/source.pdf") }
        val assets = ImageAssets(filesDir,doc)
        return thumbnail(plan,content,null,source) { assets.read(it,320) }
    }
}

class NotebookModel(app: Application) : AndroidViewModel(app) {
    internal val host = app as InkApplication
    internal var desk: Workspace? = null
    internal val life = EditorLifecycle()
    internal val catalog get() = dao
    internal val scope get() = viewModelScope
    private val epoch = host.store.generation
    internal val previousBrush get() = settings.previous()
    private val dao = host.library.dao()
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs = host.getSharedPreferences("pens",Context.MODE_PRIVATE)
    internal val palette = InkPalette(prefs)
    internal val settings = InkSettings(prefs,::applyPenPreferences)
    private val writer = PageWriter(io,{ doc,scene -> host.store.save(epoch,doc,scene) }) { e ->
        viewModelScope.launch {
            // drain() notifies observers before completing its save barrier. For a jump,
            // publish the error in savedForJump's final UI turn, when retry is actionable.
            // A durable rescue copy can navigate and still needs its own warning.
            if (e is DamagedPageException) message = e.message
            else if (requestedJump == null) message = "保存失败，退出前请重试 · ${e.message}"
        }
    }

    val counts = dao.counts()
    internal var pdf by mutableStateOf<PdfSession?>(null)
        private set
    internal var rich by mutableStateOf<RichSession?>(null)
        private set
    val infinite get() = book?.type == INFINITE_CANVAS
    private val thumbnails = Semaphore(2)
    var progress by mutableStateOf<String?>(null)
        internal set
    internal var transfer: Job? = null
    private var exporting: Uri? = null
    private val exportFailures = mutableStateListOf<String>()
    // A restore/export completion can replace message while its modal is still
    // hiding the snackbar. Remember only the rejection, never an external URI.
    private var retryPdf by mutableStateOf(false)
    val notice get() = exportFailures.firstOrNull() ?:
        if (retryPdf) "此次 PDF 未导入，请在当前操作完成后重新打开" else message
    fun dismissNotice() {
        when {
            exportFailures.isNotEmpty() -> exportFailures.removeAt(0)
            retryPdf -> retryPdf = false
            else -> message = null
        }
    }

    val folders = dao.folders()
    val notebooks by derivedStateOf { dao.notebooks(settings.shelfOrder) }
    var folder by mutableStateOf<String?>(null)
    var book by mutableStateOf<DocumentEntity?>(null)
        private set
    var pages by mutableStateOf(emptyList<PageEntity>())
        private set
    var index by mutableIntStateOf(0)
        private set
    var message by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false)
        internal set
    private var readingMode by mutableStateOf(true)
    var continuous: Boolean
        get() = readingMode
        private set(value) {
            readingMode = value
            sessions.values.forEach { it.continuous = value }
        }
    var dark: Boolean
        get() = settings.dark
        set(value) { if (value != settings.dark) settings.changeDark(value) }
    internal var zoomPercent by mutableStateOf<Int?>(null)
    var immersive by mutableStateOf(false)
    var revision by mutableIntStateOf(0)
        private set
    var reset by mutableIntStateOf(0)
        private set
    private val sessions = mutableStateMapOf<String,DocumentPaneSession>()
    private val damaged = mutableStateListOf<String>()
    private var loader: Job? = null
    private data class Jump(val row: PageEntity, val toggleLayout: Boolean,val textIndex: Int? = null)
    private var requestedJump: Jump? = null
    private var scroll: Job? = null
    private var readingDelay: Job? = null
    private var latestFocus = 0
    private var editVersion = 0L
    internal var completedJumps by mutableIntStateOf(0)
        private set
    internal var navigationError by mutableStateOf<String?>(null)
        private set
    fun clearNavigationError() {
        if (message == navigationError) message = null
        navigationError = null
    }
    private var tools = settings.readPen()

    private fun applyPenPreferences(shared: PenBox) {
        val next = shared.copy(tool=tools.tool,eraser=tools.eraser)
        if (tools == next) return
        life.stopMotion()
        if (life.writing && (tools.preset != next.preset || tools.stylusOnly != next.stylusOnly)) life.finishInput()
        tools = next
        sessions.values.forEach { it.tools = next }
        refresh()
    }

    internal fun selectBrush(type: BrushType) =
        setTools(tools.copy(tool=Tool.INK,preset=settings.remembered(type)))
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
    internal suspend fun canNavigate() = writer.flushForNavigation().await().canNavigate
    internal fun pendingSave() = writer.flushForNavigation()
    internal suspend fun awaitPage() { loader?.join() }
    override fun onCleared() {
        savePosition()
        desk?.takeIf { it.home === this }?.close()
        settings.close()
        palette.close()
        pdf?.close()
        rich?.close()
        writer.flush().invokeOnCompletion { io.cancel() }
    }

    private val frozen get() = desk?.let { it.home !== this && it.home.busy } == true
    internal fun action(block: suspend () -> Unit) {
        if (busy || frozen) return
        busy = true
        viewModelScope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { message = "操作未完成 · ${e.message}" }
            finally { busy = false }
        }
    }
    internal fun transfer(block: suspend () -> Unit) {
        if (busy || frozen) return
        busy = true
        progress = "准备文件"
        transfer = viewModelScope.launch {
            try { block() }
            catch (e: CancellationException) { message = "已取消操作"; throw e }
            catch (e: Exception) { message = "操作未完成 · ${e.message}" }
            catch (_: OutOfMemoryError) { message = "内存不足，请分批导出" }
            catch (_: StackOverflowError) { message = "PDF 页面结构异常" }
            finally { progress = null; busy = false }
        }
    }

    fun cancelTransfer() { transfer?.cancel() }

    fun importPdf(uri: Uri,external: Boolean=false) {
        val space = desk
        if (busy || frozen || space?.tabs?.values?.any { it.busy } == true) {
            retryPdf = true
            return
        }
        retryPdf = false
        transfer {
            val target = folder
            if (space != null) space.drain()
            else {
                life.finishInput()
                check(canNavigate()) { "保存未完成，请先重试保存" }
            }
            val doc = withContext(Dispatchers.IO) {
                host.importDocument(uri,target,external) { progress = it }
            }
            enter(doc)
        }
    }

    internal fun insertImage(documentId: String,pageId: String,uri: Uri) = transfer {
        val pane = active
        val current = rich
        check(pane != null && current != null && pane.documentId == documentId && pane.pageId == pageId) {
            "图片目标页面已切换，请重新选择"
        }
        progress = "正在处理图片"
        val image = current.assets.import { checkNotNull(host.contentResolver.openInputStream(uri)) }
        check(active === pane && rich === current) { "图片目标已失效" }
        val window = pane.viewportSize ?: Vec2(pane.scene.width,pane.scene.height)
        val maxW = window.x*.62f/pane.viewport.scale
        val maxH = window.y*.62f/pane.viewport.scale
        val ratio = minOf(1f,maxW/image.width,maxH/image.height,
            if (infinite) 1f else minOf(pane.scene.width/image.width,pane.scene.height/image.height))
        val w = image.width*ratio
        val h = image.height*ratio
        val origin = pane.center(infinite)-Vec2(w,h)*.5f
        val item = ImageElement(id(),pane.place(origin,w,h,infinite),-1,pane.nextLayer(),image.name)
        pane.add(item)
        selectElement(pane,item.id)
    }

    internal suspend fun search(query: String): List<SearchHit> {
        val doc = book?.id ?: return emptyList()
        val session = rich ?: return emptyList()
        if (query.isBlank()) return emptyList()
        if (!canNavigate()) error("页面尚未保存")
        if (!session.reconciled) {
            val ids = pages.map { it.id }
            withContext(Dispatchers.IO) { host.store.reconcileNotes(doc,ids) }
            session.reconciled = true
        }
        val matches = dao.search(doc,query)
        return if (rich === session) matches else emptyList()
    }

    internal fun export(request: ExportRequest, uri: Uri) {
        if (uri == exporting) return // A duplicate result cannot own an in-flight destination.
        val occupied = busy
        if (!occupied) {
            busy = true
            exporting = uri
            message = null
            progress = "准备文件"
        }
        val job = viewModelScope.launchExport(host.createdDocument(uri, request.kind), prepare = {
            request.validate(occupied, book?.id, ::canNavigate)
            val rows = if (request.kind == Output.PAGE) {
                listOf(checkNotNull(pages.find { it.id == request.pageId }) { "页面已删除" })
            } else pages
            val latest = sessions.mapValues { it.value.scene }
            val source = pdf?.source
            val assets = rich?.assets
            val board = infinite
            val generate: suspend (File) -> Unit = { stage ->
                generateExport(stage, request.kind, source, rows.plan(),
                    { p -> latest[p.pageId] ?: host.readScene(request.documentId, p) },
                    assets,board,request.keepTape) { progress = it }
            }
            generate
        }) { failure ->
            if (failure != null) exportFailures.add(failure.message)
            else message = "已导出 · ${request.kind.label}"
            if (!occupied) {
                exporting = null
                progress = null
                busy = false
            }
        }
        // A rejected request only owns its new URI, never the running transfer's cancel button.
        if (!occupied) transfer = job
    }

    internal suspend fun thumbnailFor(row: PageEntity): android.graphics.Bitmap {
        val scene = sessions[row.id]?.scene
        val tiles = pdf?.tiles
        val assets = rich?.assets
        val board = infinite
        return withContext(Dispatchers.IO) {
            thumbnails.withPermit {
                val p = row.planned()
                val current = scene ?: host.readScene(row.documentId,p)
                val sheet = if (board) InfiniteCanvas.export(current) ?: current else current
                thumbnail(p.copy(width=sheet.width,height=sheet.height),sheet,tiles) {
                    try { assets?.read(it,256) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { null }
                }
            }
        }
    }

    private fun id() = UUID.randomUUID().toString()
    fun newFolder(title: String) = action { dao.insertFolder(FolderEntity(id(),folder,title)) }
    fun rename(id: String,title: String,isFolder: Boolean) = action {
        if (isFolder) dao.renameFolder(id,title) else {
            dao.renameDocument(id,title)
            desk?.tabs?.get(id)?.renameOpen(title)
        }
    }
    internal fun move(id: String,isFolder: Boolean,from: String?,target: String?) = action {
        dao.moveItem(id,isFolder,from,target)
        if (!isFolder) {
            val opened = desk?.tabs?.get(id) ?: this
            opened.book?.takeIf { it.id == id && it.folderId != target }?.let { opened.book = it.copy(folderId=target) }
        }
    }
    fun remove(id: String,isFolder: Boolean) = action {
        val space = desk
        if (space != null) space.drain()
        else if (!canNavigate()) return@action
        val ids = dao.softDelete(id,isFolder)
        space?.discard(ids)
        if (isFolder && folder == id) folder = null
    }

    internal fun purge(id: String?,isFolder: Boolean) = action {
        desk?.drain()
        withContext(Dispatchers.IO + NonCancellable) {
            host.store.deleteDocuments { dao.purge(id,isFolder).also(settings::forgetPages) }
        }
    }

    private fun page(doc: DocumentEntity,number: Int) =
        PageEntity(id(),doc.id,number,doc.width,doc.height,doc.defaultTemplate,
            backgroundAssetName=doc.defaultBackgroundAsset,backgroundMode=doc.defaultBackgroundMode)

    fun create(title: String,paper: PaperSize,w: Float,h: Float,template: PageTemplate,infinite: Boolean=false,
               background: String?=null,mode: BackgroundMode=BackgroundMode.FILL,inherit: Boolean=true) = action {
        val docId = id()
        val parent = folder
        suspend fun insert(asset: String?) {
            val layout = if (asset == null) BackgroundMode.FILL else mode
            val paperType = if (asset == null) template.name else PageTemplate.BLANK.name
            val doc = DocumentEntity(docId,parent,title,paper.name,w,h,paperType,
                if (infinite) INFINITE_CANVAS else PAGED_NOTEBOOK,
                defaultBackgroundAsset=asset?.takeIf { inherit },
                defaultBackgroundMode=if (inherit) layout else BackgroundMode.FILL)
            dao.create(doc,page(doc,0).copy(backgroundAssetName=asset,backgroundMode=layout))
        }
        if (background == null || infinite) insert(null)
        else {
            val generation = host.store.generation
            withContext(Dispatchers.IO + NonCancellable) {
                host.store.editPages(generation,docId,coverChanged=false) {
                    host.templates.createWithPaper(background,docId,::insert)
                }
            }
        }
        enter(checkNotNull(dao.document(docId)))
    }
    fun open(doc: DocumentEntity) = action { enter(doc) }
    internal suspend fun enter(doc: DocumentEntity,targetPage: String? = null) {
        desk?.let { if (it.home === this) return it.show(doc) }
        if (book != null && !canNavigate()) return
        savePosition()
        scroll?.cancel()
        loader?.cancel()
        sessions.clear()
        damaged.clear()
        pages = dao.pages(doc.id)
        if (pages.isEmpty()) {
            dao.insertPage(page(doc,0))
            pages = dao.pages(doc.id)
        }
        val explicit = targetPage?.let { id ->
            pages.indexOfFirst { it.id == id }.also { check(it >= 0) { "目标页已移除" } }
        }
        pdf?.close()
        rich?.close()
        rich = RichSession(ImageAssets(host.filesDir,doc.id)) { failed ->
            if (book?.id == doc.id) {
                if (failed) message = "图片未能加载，请选中图片后点重试"
                refresh()
            }
        }
        book = doc
        renderers(1)
        continuous = !infinite && (prefs.all["continuous."+doc.id] as? Boolean ?: true)
        select(explicit ?: if (infinite) 0 else settings.lastPage(doc.id,pages))
    }
    private var shares = 0
    internal fun renderers(visible: Int) {
        val doc = book ?: return
        if (shares == visible && (visible == 0 || doc.type != PDF_DOCUMENT || pdf != null)) return
        shares = visible
        rich?.images?.budget(visible)
        pdf?.close()
        pdf = if (visible > 0 && doc.type == PDF_DOCUMENT) {
            val mb = host.getSystemService(ActivityManager::class.java)?.memoryClass ?: 128
            val memory = PdfMemory(mb/visible,Runtime.getRuntime().maxMemory()/visible)
            PdfSession(dao, File(host.filesDir,"documents/${doc.id}/source.pdf"),doc.id,memory,host.store)
        } else null
        refresh()
    }

    internal fun renameOpen(title: String) { book = book?.copy(title=title) }
    fun leave() = action {
        if (!canNavigate()) return@action
        savePosition()
        scroll?.cancel()
        loader?.cancel()
        pdf?.close()
        pdf = null
        if (infinite) continuous = true
        rich?.close()
        rich = null
        sessions.clear()
        damaged.clear()
        book = null
        pages = emptyList()
        immersive = false
    }
    fun addPage() {
        val current = book ?: return
        insertPage(pages.size, PageTemplate.valueOf(current.defaultTemplate), inherit=true)
    }

    fun insertPage(at: Int, template: PageTemplate, referenceIndex: Int = pages.lastIndex,
                   inherit: Boolean = false) = action {
        if (infinite) return@action
        val reference = pages[referenceIndex]
        val defaults = book?.takeIf { inherit }
        val draft = PlannedPage(id(), null, reference.width, reference.height, template,
            defaults?.defaultBackgroundAsset,defaults?.defaultBackgroundMode ?: BackgroundMode.FILL)
        changePages(pages.plan().insert(at, draft), if (at <= index) index+1 else at)
    }

    fun movePage(from: Int, to: Int) = action {
        if (infinite) return@action
        changePages(pages.plan().move(from, to), to)
    }

    fun deletePage(at: Int = index) = action {
        if (pages.size <= 1) return@action
        val next = if (at < index) index-1 else minOf(index,pages.lastIndex-1)
        changePages(pages.plan().delete(at),next,pages[at].id)
    }

    private suspend fun changePages(plan: DocumentPagePlan, target: Int, removed: String? = null) {
        val doc = book?.id ?: return
        val before = pages
        if (!canNavigate()) return
        loader?.cancel()
        var cleanupError: Exception? = null
        val after = withContext(Dispatchers.IO + NonCancellable) {
            val next = plan.pages.mapIndexed { i, p -> p.entity(doc, i) }
            try {
                host.store.editPages(epoch,doc,before.first().id != next.first().id,removed) {
                    dao.applyPlan(doc,before,next)
                }
            } catch (e: Exception) {
                if (removed == null || dao.exists(doc, removed)) throw e
                cleanupError = e
            }
            next
        }
        removed?.let { sessions.remove(it); damaged.remove(it) }
        pages = after
        select(target)
        cleanupError?.let { message = "页面已删除，文件清理失败 · ${it.message}" }
    }

    fun template(template: PageTemplate,scope: PaperScope = PaperScope.PAGE) =
        applyPaper(pages.getOrNull(index)?.id,template,null,BackgroundMode.FILL,scope)

    fun customPaper(pageId: String,name: String,mode: BackgroundMode,scope: PaperScope) =
        applyPaper(pageId,PageTemplate.BLANK,name,mode,scope)

    private fun applyPaper(pageId: String?,template: PageTemplate,name: String?,mode: BackgroundMode,scope: PaperScope) = action {
        val page = pages.getOrNull(index) ?: return@action
        if (page.id != pageId || page.sourcePdfPageIndex != null || infinite && name != null) return@action
        val doc = page.documentId
        val asset = name?.let { host.templates.copyToDocument(it,doc) }
        if (host.store.generation != epoch || pages.getOrNull(index) != page) return@action
        val first = pages.first()
        val changesFirst = (scope == PaperScope.ALL || first.id == page.id) && first.sourcePdfPageIndex == null &&
            (first.template != template.name || first.backgroundAssetName != asset || first.backgroundMode != mode)
        withContext(Dispatchers.IO) {
            host.store.editPages(epoch,doc,changesFirst) { dao.setPaper(page.id,template.name,asset,mode,scope) }
        }
        val rows = dao.pages(doc)
        val current = checkNotNull(dao.document(doc))
        if (book?.id != doc) return@action
        book = current
        pages = rows
        refresh()
    }
    private fun navigationFailed(reason: String) {
        navigationError = reason
        message = reason
    }

    // A timeout stops only this observer. PageWriter retains the revision and owns the IO job.
    private suspend fun savedForJump(): Boolean {
        val result = withTimeoutOrNull(5000) {
            // A pen can still finish on an adjacent visible sheet during continuous scrolling.
            do {
                val version = editVersion
                if (!canNavigate()) return@withTimeoutOrNull false
            } while (version != editVersion)
            true
        }
        if (result != true) navigationFailed(if (result == null) "保存仍在后台进行，请稍后重试"
            else "保存未完成，已留在当前页，请检查可用空间后重试")
        return result == true
    }

    internal fun showHit(hit: GlobalHit) {
        val ordinal = pages.indexOfFirst { it.id == hit.pageId }
        check(ordinal >= 0) { "目标页已移除" }
        select(ordinal)
        val source = hit.sourceIndex ?: return
        if (source < 0) rich?.focusText = pages[ordinal].id to (-1-source)
    }

    internal suspend fun reveal(page: Int,rect: Bounds) {
        check(page in pages.indices && !busy && canNavigate())
        select(page)
        rich?.highlight = pages[page].id to rect
        refresh()
    }

    fun toggleLayout() { if (!infinite) requestJump(pages.getOrNull(index),true) }
    fun jump(i: Int) = requestJump(pages.getOrNull(i), false)
    internal fun jump(row: PageEntity) = requestJump(row, false)
    internal fun jump(hit: SearchHit) = requestJump(pages.find { it.id == hit.pageId },false,hit.textIndex)
    internal fun boardView(view: BoardView) {
        if (!infinite || busy) return
        life.stopMotion()
        rich?.boardView = view
        rich?.focusText = null
        reset++
        refresh()
    }

    private fun requestJump(row: PageEntity?, toggle: Boolean,textIndex: Int? = null) {
        life.stopMotion()
        if (row == null || row.documentId != book?.id) return navigationFailed("目标页已失效")
        if (frozen || busy && requestedJump == null) return navigationFailed("正在处理其他操作，请稍后重试")
        clearNavigationError()
        requestedJump = Jump(row,toggle,textIndex)
        if (busy) return // One save barrier, latest destination wins.
        val interruptedScroll = scroll?.isActive == true
        scroll?.cancel()
        busy = true
        viewModelScope.launch {
            try {
                if (!savedForJump()) return@launch
                val target = requestedJump ?: return@launch
                val i = pages.indexOfFirst { it.id == target.row.id && it.documentId == target.row.documentId }
                if (i < 0) return@launch navigationFailed("目标页已移除")
                if (target.toggleLayout) {
                    continuous = !continuous
                    prefs.edit().putBoolean("continuous."+target.row.documentId,continuous).apply()
                }
                select(i)
                rich?.focusText = target.textIndex?.let { target.row.id to it }
                completedJumps++
            } catch (e: CancellationException) { throw e }
              catch (_: Exception) { navigationFailed("翻页失败，已保留当前内容，请重试") }
            finally {
                if (interruptedScroll && navigationError != null) restoreViewport()
                requestedJump = null
                busy = false
            }
        }
    }

    private fun select(i: Int) {
        if (i !in pages.indices) return
        rich?.resetPage()
        scroll?.cancel()
        reset++
        showPage(i)
    }

    private fun restoreViewport() {
        reset++
        refresh()
    }

    // Scrolling moves the viewport immediately, but never evicts dirty panes or publishes a
    // page number before the save completes. An explicit jump supersedes any pending scroll.
    internal fun focus(i: Int, viewportReset: Int) {
        if (busy || frozen || viewportReset != reset || i !in pages.indices) return
        latestFocus = i
        if (scroll?.isActive == true) return
        scroll = viewModelScope.launch {
            val saved = savedForJump()
            ensureActive()
            if (viewportReset != reset || book == null) return@launch
            if (!saved) restoreViewport()
            else showPage(latestFocus,scrolling=true)
        }
    }

    internal fun savePosition() {
        readingDelay?.cancel()
        readingDelay = null
        if (infinite || book == null || epoch != host.store.generation) return
        pages.getOrNull(index)?.let { settings.rememberPage(it,index) }
    }

    private fun showPage(i: Int,scrolling: Boolean=false) {
        loader?.cancel()
        if (i != index) rich?.resetPage(visiblePage=pages[i].id)
        index = i
        if (scrolling) {
            readingDelay?.cancel()
            readingDelay = viewModelScope.launch { delay(250); savePosition() }
        } else savePosition()
        active?.tools = tools
        refresh()
        val window = listOf(i,i-1,i+1,i-2,i+2).mapNotNull { pages.getOrNull(it) }
        loader = viewModelScope.launch {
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
                            editVersion++
                        }
                    }
                    when (result.status) {
                        LoadStatus.DAMAGED -> { damaged.add(page.id); message = "页面损坏，原件和备份已保留" }
                        LoadStatus.RECOVERED -> message = "已从备份恢复页面"
                        LoadStatus.RESCUED -> message = "原文件损坏，当前显示另存的恢复副本"
                        else -> Unit
                    }
                    if (result.status != LoadStatus.DAMAGED) {
                        pane.continuous = continuous
                        pane.tools = tools
                        sessions[page.id] = pane
                    }
                } catch (e: CancellationException) { throw e }
                  catch (e: Exception) { damaged.add(page.id); message = "读取失败 · ${e.message}" }
                refresh()
            }
        }
    }
    fun setTools(requested: PenBox) {
        life.stopMotion()
        rich?.placingText = false
        rich?.crop = null
        val next = requested.normalized()
        val old = tools
        rich?.capturing = false
        tools = next
        sessions.values.forEach { it.tools = next }
        settings.savePen(old,next)
        refresh()
    }
    fun edit(change: DocumentPaneSession.() -> Unit) {
        if (!busy && !frozen) active?.let {
            it.change()
            if (it.selectedBox() !is ImageElement) rich?.crop = null
            refresh()
        }
    }
}
