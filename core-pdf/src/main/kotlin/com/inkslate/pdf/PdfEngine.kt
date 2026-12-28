package com.inkslate.pdf

data class PdfTileKey(val page: Int,val scaleLevel: Int,val x: Int,val y: Int)
data class PdfOutlineNode(val title: String,val page: Int,val children: List<PdfOutlineNode> = emptyList())

/** M2 boundary. No PDF import or rendering is active in M1. */
interface PdfEngine : AutoCloseable {
    val pageCount: Int
    suspend fun outline(): List<PdfOutlineNode>
    suspend fun tile(key: PdfTileKey): android.graphics.Bitmap
}
