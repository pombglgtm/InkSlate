package com.inkslate.pdf

import android.content.Context
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.*
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.IdentityHashMap
import kotlinx.coroutines.*

enum class PdfFailure(val hint: String) {
    ENCRYPTED("不支持加密 PDF，请先移除密码"),
    INVALID("PDF 损坏或页面格式不受支持"),
    IO("无法读取或保存文件，请检查访问权限和可用空间"),
    LIMIT("文档过于复杂，请拆分后重试")
}

class PdfException(val failure: PdfFailure, cause: Throwable? = null) : IOException(failure.hint, cause)

internal fun PDPage.box(): PdfBox = cropBox.let {
    PdfBox(it.lowerLeftX, it.lowerLeftY, it.upperRightX, it.upperRightY, rotation)
}

internal fun memory() = MemoryUsageSetting.setupMixed(4L * 1024 * 1024)

/** Called only inside a newly acquired private directory, after syncing and closing the copy. */
internal fun publishSource(tmp: Path, source: Path, atomicMove: (Path, Path) -> Unit = { from, to ->
    Files.move(from, to, StandardCopyOption.ATOMIC_MOVE)
}) {
    if (!Files.notExists(source, LinkOption.NOFOLLOW_LINKS)) throw FileAlreadyExistsException(source.toString())
    try {
        atomicMove(tmp, source)
        return
    } catch (_: AtomicMoveNotSupportedException) {
        // Same-directory move below. Never replace an existing source.
    } catch (_: UnsupportedOperationException) {
        // The file system does not implement ATOMIC_MOVE.
    }
    Files.move(tmp, source)
}

object SourcePdf {
    @Synchronized fun initialize(context: Context) {
        if (!PDFBoxResourceLoader.isReady()) PDFBoxResourceLoader.init(context.applicationContext)
    }

    /** The directory must be newly acquired. Never clean up a pre-existing document. */
    suspend fun <T> import(
        directory: File,
        input: () -> InputStream,
        progress: (String) -> Unit,
        validateRenderer: suspend (File, Int) -> Unit,
        commit: suspend (List<PdfBox>) -> T
    ): T = withContext(Dispatchers.IO) {
        val tmp = File(directory, "source.pdf.tmp")
        val source = File(directory, "source.pdf")
        Files.createDirectories(directory.parentFile!!.toPath())
        if (!directory.mkdir()) throw PdfException(PdfFailure.IO)
        var committed = false
        var ownedCopy: File? = null
        var failure = PdfFailure.IO
        try {
            progress("正在复制 PDF")
            Files.createFile(tmp.toPath())
            ownedCopy = tmp
            input().use { stream ->
                tmp.outputStream().use { out ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        ensureActive()
                        val n = stream.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                    }
                    out.flush()
                    out.fd.sync()
                }
            }
            ensureActive()
            publishSource(tmp.toPath(), source.toPath())
            ownedCopy = source
            failure = PdfFailure.INVALID
            val boxes = PDDocument.load(source, memory()).use { pdf ->
                if (pdf.isEncrypted) throw PdfException(PdfFailure.ENCRYPTED)
                val count = pdf.numberOfPages
                require(count > 0)
                if (count > 20000) throw PdfException(PdfFailure.LIMIT)
                pdf.pages.mapIndexed { i, page ->
                    ensureActive()
                    if (i % 10 == 0) progress("解析页面 ${i + 1} / $count")
                    page.box()
                }.also { require(it.size == count) }
            }
            validateRenderer(source, boxes.size)
            ensureActive()
            failure = PdfFailure.IO
            // Do not let prompt cancellation after a successful Room transaction orphan the row.
            withContext(NonCancellable) {
                commit(boxes).also { committed = true }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: PdfException) {
            throw e
        } catch (e: InvalidPasswordException) {
            throw PdfException(PdfFailure.ENCRYPTED, e)
        } catch (e: StackOverflowError) {
            throw PdfException(PdfFailure.INVALID, e)
        } catch (e: OutOfMemoryError) {
            throw PdfException(PdfFailure.LIMIT, e)
        } catch (e: Exception) {
            throw PdfException(failure, e)
        } finally {
            if (!committed) {
                ownedCopy?.delete()
                directory.delete()
            }
        }
    }

    fun inspect(source: File): List<PdfBox> = PDDocument.load(source,memory()).use { pdf ->
        require(!pdf.isEncrypted && pdf.numberOfPages in 1..20000)
        pdf.pages.map { it.box() }.also { require(it.size == pdf.numberOfPages) }
    }

    fun outline(source: File): List<PdfOutlineNode> = PDDocument.load(source, memory()).use(::outline)

    internal fun outline(pdf: PDDocument): List<PdfOutlineNode> {
        val root = pdf.documentCatalog.documentOutline ?: return emptyList()
        val pages = IdentityHashMap<COSDictionary, Int>()
        pdf.pages.forEachIndexed { i, p -> pages[p.cosObject] = i }
        val visited = IdentityHashMap<COSDictionary, Boolean>()
        fun siblings(first: PDOutlineItem?, depth: Int): List<PdfOutlineNode> = buildList {
            var node = first
            while (node != null && depth < 32 && visited.size < 10000) {
                val item = node
                if (visited.put(item.cosObject, true) != null) break
                val target = try {
                    item.findDestinationPage(pdf)?.let { pages[it.cosObject] }
                } catch (_: Exception) { null }
                add(PdfOutlineNode(item.title?.take(512) ?: "无标题", target, siblings(item.firstChild, depth + 1)))
                node = item.nextSibling
            }
        }
        return siblings(root.firstChild, 0)
    }

    suspend fun extract(source: File, indices: List<Int>, beforePage: suspend () -> Unit = {},
                        consume: suspend (Int, String) -> Unit) {
        PDDocument.load(source, memory()).use { pdf ->
            val stripper = PDFTextStripper().apply { sortByPosition = true }
            for (i in indices) {
                currentCoroutineContext().ensureActive()
                beforePage()
                require(i in 0 until pdf.numberOfPages)
                stripper.startPage = i + 1
                stripper.endPage = i + 1
                val text = stripper.getText(pdf).trim()
                if (text.length > 400000) throw PdfException(PdfFailure.LIMIT)
                consume(i, text)
            }
        }
    }
}
