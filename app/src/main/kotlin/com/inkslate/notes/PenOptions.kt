package com.inkslate.notes

import com.inkslate.canvas.Preset
import com.inkslate.canvas.PenBox
import kotlin.math.roundToInt

internal fun quantizeWidth(value: Float): Float {
    require(value.isFinite())
    return (value.coerceIn(1f,48f)*2).roundToInt()/2f
}

internal fun widthLabel(value: Float): String = quantizeWidth(value).toString().removeSuffix(".0")

internal fun Preset.quantized() = copy(width=quantizeWidth(width))
internal fun PenBox.normalized() = copy(
    preset=preset.quantized(),favorites=favorites.map { it.quantized() }.distinct()
)
