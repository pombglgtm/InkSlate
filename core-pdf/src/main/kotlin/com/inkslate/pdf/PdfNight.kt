package com.inkslate.pdf

import android.graphics.ColorMatrix

/** Display preference only. The page plan, decoded tiles and exporters never receive it. */
enum class PdfNight { SMART, DIM }

const val NIGHT_PAPER = 0xff1e1e1e.toInt()

/**
 * BT.601 luma Y = w·RGB. Inverting the three channels reverses both luma and
 * chroma. A half-turn in the constant-luma plane restores the chroma direction.
 * Compress luma to [30,226] and chroma uniformly: C' = 226 - 196Y/255 + .22(C-Y).
 * The extreme channels (pure blue and yellow) stay inside [0,255], so clipping
 * cannot change hue. The alpha row is the identity. Each painter owns its filter.
 */
fun pdfNightMatrix(): ColorMatrix {
    val weights = floatArrayOf(.299f,.587f,.114f)
    val chroma = .22f
    val matrix = ColorMatrix()
    for (row in 0..2) {
        for (column in 0..2) {
            matrix.array[row*5+column] = (if (row==column) chroma else 0f) -
                (196f/255f+chroma)*weights[column]
        }
        matrix.array[row*5+4] = 226f
    }
    return matrix
}
