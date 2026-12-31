package com.inkslate.pdf

import com.inkslate.canvas.BackgroundMode
import com.inkslate.canvas.PageMargins
import com.inkslate.canvas.PageTemplate
import com.inkslate.canvas.Vec2

data class PdfOutlineNode(
    val title: String,
    val sourcePdfPageIndex: Int?,
    val children: List<PdfOutlineNode> = emptyList()
)

data class PlannedPage(
    val pageId: String,
    val sourcePdfPageIndex: Int?,
    val width: Float,
    val height: Float,
    val template: PageTemplate = PageTemplate.BLANK,
    val backgroundAssetName: String? = null,
    val backgroundMode: BackgroundMode = BackgroundMode.FILL,
    val margins: PageMargins = PageMargins()
) {
    val pdfRect get() = margins.rect(width,height)
    val totalW get() = margins.totalW(width)
    val totalH get() = margins.totalH(height)
    internal fun marginPaper() = PlannedPage(pageId,null,totalW,totalH,margins.pattern)

    init {
        require(pageId.isNotBlank() && (sourcePdfPageIndex == null || sourcePdfPageIndex >= 0))
        require(sourcePdfPageIndex == null || backgroundAssetName == null)
        margins.checkSize(width,height)
    }
}

/** List position is the logical index. File identity and source indices never change. */
class DocumentPagePlan(input: List<PlannedPage>) {
    val pages = input.toList()
    private val logical = mutableMapOf<Int, Int>()

    init {
        require(pages.isNotEmpty() && pages.distinctBy { it.pageId }.size == pages.size)
        pages.forEachIndexed { i, p ->
            p.sourcePdfPageIndex?.let { require(logical.put(it, i) == null) }
        }
    }

    fun logicalIndex(source: Int): Int? = logical[source]

    fun insert(at: Int, page: PlannedPage): DocumentPagePlan {
        require(page.sourcePdfPageIndex == null)
        return DocumentPagePlan(pages.toMutableList().apply { add(at, page) })
    }

    fun delete(at: Int) = DocumentPagePlan(pages.toMutableList().apply { removeAt(at) })

    fun move(from: Int, to: Int) = DocumentPagePlan(pages.toMutableList().apply {
        add(to, removeAt(from))
    })
}

/** Effective crop rectangle in unrotated PDF user space. Rotation is clockwise. */
data class PdfBox(val left: Float, val bottom: Float, val right: Float, val top: Float, val rotation: Int) {
    init {
        require(rotation in listOf(0, 90, 180, 270))
        require(right - left in 1f..100000f && top - bottom in 1f..100000f)
    }
    val width get() = if (rotation % 180 == 0) right - left else top - bottom
    val height get() = if (rotation % 180 == 0) top - bottom else right - left

    /** Margins are visual, but the page dictionaries use unrotated user space. */
    fun expanded(m: PageMargins) = when (rotation) {
        0 -> PdfBox(left-m.left,bottom-m.bottom,right+m.right,top+m.top,rotation)
        90 -> PdfBox(left-m.top,bottom-m.left,right+m.bottom,top+m.right,rotation)
        180 -> PdfBox(left-m.right,bottom-m.top,right+m.left,top+m.bottom,rotation)
        else -> PdfBox(left-m.bottom,bottom-m.right,right+m.top,top+m.left,rotation)
    }

    fun pdf(p: Vec2) = when (rotation) {
        0 -> Vec2(left + p.x, top - p.y)
        90 -> Vec2(left + p.y, bottom + p.x)
        180 -> Vec2(right - p.x, bottom + p.y)
        else -> Vec2(right - p.y, top - p.x)
    }

    fun canvas(p: Vec2) = when (rotation) {
        0 -> Vec2(p.x - left, top - p.y)
        90 -> Vec2(p.y - bottom, p.x - left)
        180 -> Vec2(right - p.x, p.y - bottom)
        else -> Vec2(top - p.y, right - p.x)
    }
}
