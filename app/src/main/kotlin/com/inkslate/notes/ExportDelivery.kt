package com.inkslate.notes

import com.inkslate.pdf.PageRange
import com.inkslate.storage.PageEntity
import java.io.File
import java.io.OutputStream
import java.io.Serializable
import java.util.BitSet
import kotlinx.coroutines.*

internal enum class Output(val label: String, val suffix: String) {
    VECTOR("批注 PDF · 保留原文", ".pdf"), PAGE("当前页 PNG", ".png"), STRIP("全部页面长图 PNG", "-长图.png")
}

/** Capture the logical selection when the picker is launched. A bit per page keeps
 * the saved Activity state small, even for a long book. Never reinterpret positions
 * after a reorder, a restore or a close/reopen while the provider was in front. */
internal data class PageSubset(private val order: String, private val positions: BitSet) : Serializable {
    fun select(rows: List<PageEntity>,currentOrder: String): List<PageEntity> {
        check(currentOrder == order) { "页序已变更，请重新选择导出范围" }
        return rows.filterIndexed { i,_ -> positions[i] }.also {
            check(it.isNotEmpty() && it.size == positions.cardinality()) { "请重新选择导出页面" }
        }
    }

    companion object {
        fun of(document: OpenDocument,range: PageRange? = null): PageSubset {
            val bits = BitSet(document.pages.size)
            if (range == null) check(document.annotations.ready) { "请等待批注索引完成" }
            document.pages.forEachIndexed { i,row ->
                if (range?.contains(i+1) ?: (row.bookmarked || row.id in document.annotations)) bits.set(i)
            }
            require(!bits.isEmpty) { "没有符合条件的页面" }
            return PageSubset(document.pageOrder,bits)
        }
    }
}

internal data class ExportRequest(val kind: Output, val documentId: String, val pageId: String,
                                  val keepTape: Boolean = false, val subset: PageSubset? = null,
                                  val originalOnly: Boolean = false) : Serializable {
    fun rows(document: OpenDocument): List<PageEntity> {
        check(document.book.id == documentId) { "文档已切换" }
        if (subset != null) {
            check(kind == Output.VECTOR && document.book.type != INFINITE_CANVAS)
            return subset.select(document.pages,document.pageOrder)
        }
        return if (kind == Output.PAGE) {
            listOf(checkNotNull(document.pages.find { it.id == pageId }) { "页面已删除" })
        } else document.pages
    }

    suspend fun validate(busy: Boolean, currentId: String?, save: suspend () -> Boolean) {
        check(!busy) { "另一项操作正在进行" }
        check(documentId == currentId) { "文档已切换" }
        check(save()) { "保存未完成，请重试" }
    }
}

/** One pending ACTION_CREATE_DOCUMENT launch. Persist the request, never a returned URI. */
internal class ExportPicker : Serializable {
    private var pending: ExportRequest? = null

    fun begin(request: ExportRequest): Boolean {
        if (pending != null) return false
        pending = request
        return true
    }

    fun <T : Any> receive(target: T?, export: (ExportRequest, T) -> Unit) {
        val request = pending ?: return
        pending = null
        if (target != null) export(request, target)
    }
}

/** Only constructed for the fresh result of CreateDocument. All callbacks run on IO. */
internal class CreatedDocument(
    val newStage: () -> File,
    val open: () -> OutputStream?,
    val delete: () -> Boolean,
    protectedTarget: () -> Boolean
) {
    // Check once before opening or discarding. Never mistake our own partial bytes for old data.
    val isProtected by lazy(protectedTarget)
}

internal enum class Cleanup { DELETED, UNCONFIRMED, PROTECTED }

internal class ExportFailure(val cause: Throwable, val cleanup: Cleanup) {
    val message: String get() {
        val reason = when (cause) {
            is CancellationException -> "已取消导出"
            is OutOfMemoryError -> "导出失败，内存不足，请分批导出"
            is StackOverflowError -> "导出失败，PDF 页面结构异常"
            else -> "导出失败 · ${cause.message ?: "无法写入目标文件"}"
        }
        return when (cleanup) {
            Cleanup.DELETED -> reason
            Cleanup.UNCONFIRMED -> "$reason。目标位置可能残留空文件或残缺文件，请手动清理"
            Cleanup.PROTECTED -> "$reason。已保留原文件，请另选新文件"
        }
    }
}

/**
 * Enter the try block synchronously, even if the scope was already cancelled.
 * A successful close commits the export on IO, before a cancellable return to the UI.
 */
internal fun CoroutineScope.launchExport(
    target: CreatedDocument,
    prepare: suspend () -> suspend (File) -> Unit,
    finish: (ExportFailure?) -> Unit
): Job = launch(start = CoroutineStart.UNDISPATCHED) {
    var completed = false
    var failure: Throwable? = null
    try {
        ensureActive()
        val generate = prepare()
        withContext(Dispatchers.IO) {
            val stage = target.newStage()
            try {
                generate(stage)
                ensureActive()
                check(stage.length() > 0) { "没有生成可写入的内容" }
                check(!target.isProtected) { "无法确认目标是新文件" }
                ensureActive()
                checkNotNull(target.open()) { "无法打开目标文件" }.use { output ->
                    stage.inputStream().use { input ->
                        val buffer = ByteArray(65536)
                        while (true) {
                            ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                        }
                    }
                    ensureActive()
                    output.flush()
                }
                completed = true
            } finally {
                try { stage.delete() } catch (_: SecurityException) { /* Preserve the export result. */ }
            }
        }
    } catch (e: Throwable) {
        failure = e
        if (e is CancellationException ||
            (e !is Exception && e !is OutOfMemoryError && e !is StackOverflowError)) throw e
    } finally {
        if (completed) finish(null)
        else withContext(NonCancellable) {
            // Keep the return from IO non-cancellable too, so the failure notice reaches the UI.
            val cleanup = withContext(Dispatchers.IO) {
                try {
                    when {
                        target.isProtected -> Cleanup.PROTECTED
                        target.delete() -> Cleanup.DELETED
                        else -> Cleanup.UNCONFIRMED
                    }
                } catch (_: Exception) { Cleanup.UNCONFIRMED }
            }
            finish(ExportFailure(checkNotNull(failure), cleanup))
        }
    }
}
