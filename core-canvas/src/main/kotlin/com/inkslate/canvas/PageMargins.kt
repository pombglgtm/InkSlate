package com.inkslate.canvas

import kotlin.math.roundToInt

/** Insets in visual page coordinates, independent of the PDF's intrinsic rotation. */
data class PageMargins(
    val left: Float = 0f, val right: Float = 0f, val top: Float = 0f, val bottom: Float = 0f,
    val pattern: PageTemplate = PageTemplate.BLANK
) {
    val expanded get() = left > 0f || right > 0f || top > 0f || bottom > 0f
    fun contentTransform(view: ViewportTransform) = if (left == 0f && top == 0f) view
        else view.pan(Vec2(left,top)*view.scale)
    fun rect(width: Float,height: Float) = Bounds(left,top,left+width,top+height)
    fun totalW(width: Float) = width + left + right
    fun totalH(height: Float) = height + top + bottom

    fun checkSize(width: Float,height: Float) {
        require(width in 1f..100000f && height in 1f..100000f &&
            left in 0f..width*1.5f && right in 0f..width*1.5f &&
            top in 0f..height*1.5f && bottom in 0f..height*1.5f &&
            totalW(width) in 1f..minOf(100000f,WORLD_LIMIT) &&
            totalH(height) in 1f..minOf(100000f,WORLD_LIMIT) &&
            pattern in patterns) { "留白超过页面尺寸限制" }
    }

    companion object {
        val patterns = listOf(PageTemplate.BLANK,PageTemplate.RULED,PageTemplate.DOTTED,PageTemplate.GRID)
        fun pattern(value: String) = patterns.find { it.name == value } ?: PageTemplate.BLANK
    }
}

/** The persisted excerpt never includes the paper outside the original crop. */
fun Bounds.excerptArea(normalized: Bounds) = Bounds(
    l + normalized.l*width,t + normalized.t*height,l + normalized.r*width,t + normalized.b*height)

fun Bounds.excerptPoint(point: Vec2) = Vec2(
    ((point.x-l)/width).coerceIn(0f,1f),((point.y-t)/height).coerceIn(0f,1f))

/** Fractions of each page's own unmodified dimensions. Never compound the previous extension. */
data class MarginRatios(
    val left: Float = 0f,val right: Float = 0f,val top: Float = 0f,val bottom: Float = 0f,
    val pattern: PageTemplate = PageTemplate.BLANK
) {
    // Whole percentage stops are exact in decimal. Avoid a Float multiply rounding
    // 30% of 800pt up to 240.00002pt (one extra raster row on some PDF readers).
    private fun side(base: Float,ratio: Float,previous: Float?): Float {
        if (previous != null && previous/base == ratio) return previous
        val percent = (ratio*100).roundToInt()
        return if (percent/100f == ratio) (base.toDouble()*percent/100.0).toFloat() else ratio*base
    }

    fun on(width: Float,height: Float,previous: PageMargins? = null): PageMargins {
        require(listOf(left,right,top,bottom).all { it in 0f..1.5f }) { "留白应在 0% 到 150% 之间" }
        return PageMargins(side(width,left,previous?.left),side(width,right,previous?.right),
            side(height,top,previous?.top),side(height,bottom,previous?.bottom),pattern)
            .also { it.checkSize(width,height) }
    }
}

private fun SceneElement.translated(delta: Vec2): SceneElement = when (this) {
    is StrokeElement -> copy(points=points.map { it.at(it.pos+delta) })
    is ShapeElement -> copy(frame=frame.move(delta),geometry=geometry?.mapped { it+delta })
    is TextElement -> copy(frame=frame.move(delta))
    is ImageElement -> copy(frame=frame.move(delta))
    is ExcerptCardElement -> copy(frame=frame.move(delta))
    is TapeElement -> copy(frame=frame.move(delta))
}

/** A page edit creates a fresh immutable scene. Sessions on the old coordinate system
 * must be retired together after the new scene has been durably committed. */
fun PageScene.reframe(baseW: Float,baseH: Float,old: PageMargins,next: PageMargins): PageScene {
    old.checkSize(baseW,baseH)
    next.checkSize(baseW,baseH)
    require(width == old.totalW(baseW) && height == old.totalH(baseH)) { "页面尺寸与保存的笔迹不一致" }
    val delta = Vec2(next.left-old.left,next.top-old.top)
    val paper = Bounds(0f,0f,next.totalW(baseW),next.totalH(baseH))
    // Existing ink can already overhang a different edge, e.g. a wide highlighter cap.
    fun clipped(p: Vec2) = (next.left < old.left && p.x < 0f) ||
        (next.right < old.right && p.x > paper.r) ||
        (next.top < old.top && p.y < 0f) ||
        (next.bottom < old.bottom && p.y > paper.b)
    val updated = if (delta.x == 0f && delta.y == 0f) elements else elements.map { it.translated(delta) }
    for (element in updated) {
        // Padding for line caps and the full rotated frame, even if an image is temporarily cropped.
        val corners = element.bounds.corners
        val frame = if (element is ImageElement) element.handles() else emptyList()
        require(corners.none(::clipped) && frame.none(::clipped)) {
            "该留白区已有笔迹或内容，请先移开或清除后再缩小留白"
        }
        require(corners.all { it.writable() } && frame.all { it.writable() }) { "图元超出安全范围" }
    }
    return copy(width=paper.r,height=paper.b,elements=updated)
}
