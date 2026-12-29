package com.inkslate.notes

import com.inkslate.canvas.Preset
import com.inkslate.canvas.PenBox
import com.inkslate.canvas.DocumentPaneSession
import com.inkslate.canvas.StrokeElement
import com.inkslate.canvas.ShapeElement
import com.inkslate.canvas.TextElement
import com.inkslate.canvas.Tool
import kotlin.math.roundToInt

internal fun quantizeWidth(value: Float): Float {
    require(value.isFinite())
    return (value.coerceIn(1f,48f)*2).roundToInt()/2f
}

internal fun widthLabel(value: Float): String = quantizeWidth(value).toString().removeSuffix(".0")

internal fun Preset.quantized() = copy(width=quantizeWidth(width))
internal fun PenBox.withInkColor(color: Int) = copy(tool = Tool.INK, preset = preset.copy(color = color))
internal fun DocumentPaneSession.selectedInkColor() = scene.elements.firstNotNullOfOrNull {
    if (it.id !in selected) null else when (it) {
        is StrokeElement -> it.colorArgb
        is ShapeElement -> it.colorArgb
        is TextElement -> it.colorArgb
        else -> null
    }
} ?: tools.preset.color
internal fun PenBox.normalized() = copy(
    preset=preset.quantized(),favorites=favorites.map { it.quantized() }.distinct()
)
