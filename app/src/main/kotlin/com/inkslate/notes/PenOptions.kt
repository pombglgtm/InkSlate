package com.inkslate.notes

import com.inkslate.canvas.Preset
import com.inkslate.canvas.BrushType
import com.inkslate.canvas.PenBox
import com.inkslate.canvas.DocumentPaneSession
import com.inkslate.canvas.StrokeElement
import com.inkslate.canvas.ShapeElement
import com.inkslate.canvas.TextElement
import com.inkslate.canvas.TapeElement
import com.inkslate.canvas.Tool
import kotlin.math.roundToInt

internal fun quantizeWidth(value: Float): Float {
    require(value.isFinite())
    return (value.coerceIn(1f,48f)*2).roundToInt()/2f
}

internal fun widthLabel(value: Float): String = quantizeWidth(value).toString().removeSuffix(".0")

internal fun Preset.quantized() = copy(width=quantizeWidth(width),
    markerOpacity=if (brush == BrushType.HIGHLIGHTER && markerOpacity.isFinite())
        (markerOpacity.coerceIn(.15f,.65f)*100).roundToInt()/100f else .38f)

internal fun BrushType.defaultPen() = when (this) {
    BrushType.FOUNTAIN_PEN -> Preset()
    BrushType.BALLPOINT -> Preset(this,width=2.5f)
    BrushType.HIGHLIGHTER -> Preset(this,HIGHLIGHT_YELLOW,22f)
    BrushType.DASHED -> Preset(this,width=3f)
    BrushType.LASER -> Preset(this,0xfff13355.toInt(),4f)
}

internal fun Preset.encodePen() = "$brush|$color|$width" +
    if (brush == BrushType.HIGHLIGHTER) "|$markerOpacity" else ""

internal fun decodePen(value: Any?,memory: Boolean = false): Preset? {
    val parts = (value as? String)?.split('|') ?: return null
    if (parts.size !in 3..4) return null
    val brush = BrushType.entries.find { it.name == parts[0] } ?: return null
    val color = parts[1].toIntOrNull() ?: return null
    val width = parts[2].toFloatOrNull()?.takeIf { it.isFinite() } ?: return null
    if (memory && (width !in 1f..48f || color ushr 24 != 255)) return null
    val opacity = parts.getOrNull(3)?.toFloatOrNull()?.takeIf { it in .15f.. .65f } ?: .38f
    return Preset(brush,color,width,opacity).quantized()
}

internal fun PenBox.withInkColor(color: Int) = copy(tool = Tool.INK, preset = preset.copy(color = color))
internal fun DocumentPaneSession.selectedInkColor() = scene.elements.firstNotNullOfOrNull {
    if (it.id !in selected) null else when (it) {
        is StrokeElement -> it.colorArgb
        is ShapeElement -> it.colorArgb
        is TextElement -> it.colorArgb
        is TapeElement -> it.colorArgb
        else -> null
    }
} ?: tools.preset.color
internal fun PenBox.normalized() = copy(
    preset=preset.quantized(),favorites=favorites.map { it.quantized() }.distinct()
)
