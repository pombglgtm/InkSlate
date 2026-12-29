package com.inkslate.notes

import android.net.Uri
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

internal fun PageEntity.planned() =
    PlannedPage(id, sourcePdfPageIndex, width, height, PageTemplate.valueOf(template))

internal fun List<PageEntity>.plan() = DocumentPagePlan(map(PageEntity::planned))

internal fun PlannedPage.entity(doc: String, index: Int) =
    PageEntity(pageId, doc, index, width, height, template.name, sourcePdfPageIndex)

internal class PdfSession(private val dao: LibraryDao, val source: File, private val doc: String) : Closeable {
    val tiles = PdfTiles(source)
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
                if (pending.isNotEmpty()) SourcePdf.extract(source, pending.keys.toList()) { i, text ->
                    ensureActive()
                    dao.indexPage(pending.getValue(i), text)
                    status = "正在索引 ${++count} / $total"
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
    uri: Uri, folder: String?, progress: (String) -> Unit
): DocumentEntity {
    val docId = UUID.randomUUID().toString()
    val title = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { if (it.moveToFirst()) it.getString(0) else null }
        ?.substringBeforeLast('.')?.trim()?.take(80)?.takeIf { it.isNotBlank() } ?: "PDF 文档"
    return SourcePdf.import(File(filesDir, "documents/$docId"),
        { requireNotNull(contentResolver.openInputStream(uri)) }, progress, PdfTiles::validate) { sizes ->
        val doc = DocumentEntity(docId, folder, title, "PDF", sizes[0].width, sizes[0].height,
            PageTemplate.BLANK.name, PDF_DOCUMENT)
        val rows = sizes.mapIndexed { i, box ->
            PageEntity(UUID.randomUUID().toString(), doc.id, i, box.width, box.height, doc.defaultTemplate, i)
        }
        library.dao().importPdf(doc, rows)
        doc
    }
}

internal enum class Output(val label: String, val suffix: String) {
    VECTOR("批注 PDF · 保留原文", ".pdf"), PAGE("当前页 PNG", ".png"), STRIP("全部页面长图 PNG", "-长图.png")
}

internal suspend fun InkApplication.readScene(doc: String, page: PlannedPage): PageScene {
    val read = store.read(doc, page.pageId)
    check(read.status != LoadStatus.DAMAGED) { "页面损坏，已停止导出" }
    return read.scene ?: PageScene(page.pageId, page.width, page.height)
}

internal suspend fun InkApplication.exportDocument(
    uri: Uri, kind: Output, source: File?, plan: DocumentPagePlan,
    scene: suspend (PlannedPage) -> PageScene, progress: (String) -> Unit
) {
    val stage = File.createTempFile("export-", kind.suffix, cacheDir)
    try {
        val onPage = { n: Int -> progress("正在导出 $n / ${plan.pages.size}") }
        if (kind == Output.VECTOR) VectorExport.write(source, plan, stage, scene, onPage)
        else PngExport.write(source, plan, stage, scene, onPage)
        currentCoroutineContext().ensureActive()
        progress("正在写入文件")
        // Only open the destination once the complete document has been produced.
        check(stage.length() > 0)
        requireNotNull(contentResolver.openOutputStream(uri, "wt")).use { output ->
            stage.inputStream().use { input ->
                val buffer = ByteArray(65536)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                }
                output.flush()
            }
        }
    } finally { stage.delete() }
}
