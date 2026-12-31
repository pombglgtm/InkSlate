package com.inkslate.notes

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.compose.runtime.*
import com.inkslate.canvas.*
import com.inkslate.pdf.*
import com.inkslate.storage.*
import java.io.Closeable
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*

internal const val PDF_DOCUMENT = "PDF_DOCUMENT"
internal const val PAGED_NOTEBOOK = "PAGED_NOTEBOOK"
internal const val INFINITE_CANVAS = "INFINITE_CANVAS"

internal fun PageEntity.planned() =
    PlannedPage(id, sourcePdfPageIndex, width, height, PageTemplate.valueOf(template), backgroundAssetName, backgroundMode, margins)

internal fun List<PageEntity>.plan() = DocumentPagePlan(map(PageEntity::planned))

internal fun PlannedPage.entity(doc: String, index: Int) =
    PageEntity(pageId, doc, index, width, height, template.name, sourcePdfPageIndex, backgroundAssetName, backgroundMode)
        .withMargins(margins)

internal class PdfSession(private val dao: LibraryDao, val source: File, private val doc: String,
    memory: PdfMemory, private val files: PageFiles) : Closeable {
    private val epoch = files.generation
    val tiles = PdfTiles(source, memory)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var indexing: Job? = null
    var outline by mutableStateOf<List<PdfOutlineNode>?>(null)
        private set
    var outlineError by mutableStateOf(false)
        private set
    var status by mutableStateOf("正在检查索引")
        private set
    var indexingNow by mutableStateOf(false)
        private set

    init {
        scope.launch {
            try { outline = SourcePdf.outline(source) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { outlineError = true }
            catch (_: StackOverflowError) { outlineError = true }
            catch (_: OutOfMemoryError) { outlineError = true }
        }
        resume()
    }

    fun resume() {
        if (indexing?.isCompleted == false) return
        indexingNow = true
        indexing = scope.launch {
            try {
                val pdfPages = dao.pages(doc).filter { it.sourcePdfPageIndex != null }
                val complete = dao.indexed(doc).toHashSet()
                val pending = pdfPages.filterNot { it.id in complete }.associateBy { it.sourcePdfPageIndex!! }
                val total = pdfPages.size
                var count = total - pending.size
                status = "正在索引 $count / $total"
                if (pending.isNotEmpty()) {
                    tiles.awaitBackground()
                    SourcePdf.extract(source, pending.keys.toList(), tiles::awaitBackground) { i, text ->
                        ensureActive()
                        files.index(epoch,pending.getValue(i),text)
                        status = "正在索引 ${++count} / $total"
                    }
                }
                status = "索引已完成"
            } catch (e: CancellationException) {
                status = "索引已暂停"
                throw e
            } catch (_: Exception) { status = "索引中断，可重试" }
              catch (_: StackOverflowError) { status = "页面结构异常" }
              catch (_: OutOfMemoryError) { status = "页面过于复杂" }
            finally { indexingNow = false }
        }
    }

    fun pause() { indexing?.cancel() }
    suspend fun search(query: String) = dao.search(doc, query)

    override fun close() {
        scope.cancel()
        tiles.close()
    }
}

internal suspend fun InkApplication.importDocument(
    uri: Uri, folder: String?, external: Boolean, progress: (String) -> Unit
): DocumentEntity {
    val docId = UUID.randomUUID().toString()
    if (external) checkPdfGrant(uri)
    val name = if (uri.scheme == ContentResolver.SCHEME_FILE) uri.path?.let { File(it).name } else try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    } catch (_: SecurityException) { throw PdfException(PdfFailure.IO) }
      catch (_: RuntimeException) { null } // A streaming provider may not expose metadata.
    val title = name?.substringBeforeLast('.')?.trim()?.take(80)?.takeIf { it.isNotBlank() } ?: "PDF 文档"
    return SourcePdf.import(File(filesDir, "documents/$docId"),
        {
            if (external && uri.scheme == ContentResolver.SCHEME_FILE) openSharedPdf(uri)
            else requireNotNull(contentResolver.openInputStream(uri))
        }, progress, PdfTiles::validate) { sizes ->
        val doc = DocumentEntity(docId, folder, title, "PDF", sizes[0].width, sizes[0].height,
            PageTemplate.BLANK.name, PDF_DOCUMENT)
        val rows = sizes.mapIndexed { i, box ->
            PageEntity(UUID.randomUUID().toString(), doc.id, i, box.width, box.height, doc.defaultTemplate, i)
        }
        // Nothing fallible after the Room commit. SourcePdf owns the file until this returns.
        library.dao().importPdf(doc, rows)
    }
}

internal suspend fun InkApplication.readScene(doc: String, page: PlannedPage): PageScene {
    val read = store.read(doc, page.pageId)
    check(read.status != LoadStatus.DAMAGED) { "页面损坏，已停止导出" }
    return read.scene ?: PageScene(page.pageId, page.totalW, page.totalH)
}

internal fun InkApplication.createdDocument(uri: Uri, kind: Output) = createdDocument(uri,kind.suffix)
internal fun InkApplication.createdDocument(uri: Uri, suffix: String) = CreatedDocument(
    newStage = { File.createTempFile("export-", suffix, cacheDir) },
    open = { contentResolver.openOutputStream(uri, "wt") },
    delete = { DocumentsContract.deleteDocument(contentResolver, uri) },
    protectedTarget = {
        // Only CreateDocument grants ownership. Reject a provider that returns existing content.
        uri.scheme != ContentResolver.SCHEME_CONTENT || try {
            contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
                val column = it.getColumnIndex(OpenableColumns.SIZE)
                column >= 0 && it.moveToFirst() && !it.isNull(column) && it.getLong(column) > 0
            } == true
        } catch (_: Exception) { false } // Some write-only providers expose no size.
    }
)

internal suspend fun generateExport(
    stage: File, kind: Output, source: File?, plan: DocumentPagePlan,
    scene: suspend (PlannedPage) -> PageScene,
    assets: ImageAssets? = null, infinite: Boolean = false, keepTape: Boolean = false,
    originalOnly: Boolean = false, progress: (String) -> Unit
) {
    val board = if (infinite) {
        require(source == null)
        checkNotNull(InfiniteCanvas.export(scene(plan.pages.single()).forExport(keepTape))) { "画布为空，请先添加内容" }
    } else null
    val sheets = if (board == null) plan else DocumentPagePlan(listOf(
        plan.pages.single().copy(width=board.width,height=board.height)))
    val current: suspend (PlannedPage) -> PageScene = { board ?: scene(it) }
    val onPage = { n: Int -> progress("正在导出 $n / ${sheets.pages.size}") }
    val image = { name: String -> checkNotNull(assets) { "缺少图片资源" }.read(name) }
    if (kind == Output.VECTOR) VectorExport.write(source, sheets, stage, current, image, keepTape, originalOnly, onPage)
    else PngExport.write(source, sheets, stage, current, image, keepTape, onPage)
    progress("正在写入文件")
}
