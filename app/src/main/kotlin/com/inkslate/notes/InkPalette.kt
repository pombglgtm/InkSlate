package com.inkslate.notes

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import java.io.Closeable
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class InkSwatch(val name: String, val color: Int)
internal const val HIGHLIGHT_YELLOW = 0xffffbf25.toInt()

internal val builtInInks = listOf(
    InkSwatch("墨蓝", 0xff18243a.toInt()), InkSwatch("石墨", 0xff475569.toInt()),
    InkSwatch("海蓝", 0xff225dd4.toInt()), InkSwatch("松青", 0xff14786c.toInt()),
    InkSwatch("朱红", 0xffc63d48.toInt()), InkSwatch("纯黑", 0xff000000.toInt()),
    InkSwatch("紫藤", 0xff8043a4.toInt()), InkSwatch("靛青", 0xff4541a1.toInt()),
    InkSwatch("栗棕", 0xff925132.toInt()), InkSwatch("莓红", 0xffad3166.toInt()),
    InkSwatch("琥珀", HIGHLIGHT_YELLOW), InkSwatch("珊瑚", 0xffff9275.toInt()),
    InkSwatch("玫粉", 0xffed70b0.toInt()), InkSwatch("香芋", 0xffc7aeff.toInt()),
    InkSwatch("天蓝", 0xff78cfff.toInt()), InkSwatch("浅黄", 0xfffff190.toInt()),
    InkSwatch("青柠", 0xffbeeb66.toInt()), InkSwatch("草绿", 0xff83db75.toInt()),
    InkSwatch("薄荷", 0xff77e3c6.toInt()), InkSwatch("云白", 0xfff5f7fa.toInt())
)

private val hexPattern = Regex("#[0-9A-Fa-f]{6}")
internal fun parseRgb(text: String): Int? =
    if (hexPattern.matches(text)) text.substring(1).toInt(16) or 0xff000000.toInt() else null

internal fun rgbHex(color: Int) = "#" + (color and 0xffffff).toString(16).padStart(6, '0').uppercase()

internal data class Hsv(val hue: Float, val saturation: Float, val value: Float)

internal fun rgbToHsv(rgb: Int): Hsv {
    val r = rgb ushr 16 and 255
    val g = rgb ushr 8 and 255
    val b = rgb and 255
    val peak = maxOf(r,g,b)
    val span = (peak - minOf(r,g,b)).toFloat()
    if (span == 0f) return Hsv(0f,0f,peak/255f)
    val sector = when (peak) {
        r -> (g-b)/span
        g -> 2f+(b-r)/span
        else -> 4f+(r-g)/span
    }
    return Hsv((sector*60+360)%360,span/peak,peak/255f)
}

internal fun hsvToRgb(hsv: Hsv): Int {
    val h = ((hsv.hue%360+360)%360)/60
    val v = hsv.value.coerceIn(0f,1f)
    val c = v*hsv.saturation.coerceIn(0f,1f)
    val x = c*(1-abs(h%2-1))
    fun channel(level: Float) = ((v-c+level)*255).roundToInt()
    fun rgb(r: Float,g: Float,b: Float) =
        0xff000000.toInt() or (channel(r) shl 16) or (channel(g) shl 8) or channel(b)
    return when (h.toInt()) {
        0 -> rgb(c,x,0f)
        1 -> rgb(x,c,0f)
        2 -> rgb(0f,c,x)
        3 -> rgb(0f,x,c)
        4 -> rgb(x,0f,c)
        else -> rgb(c,0f,x)
    }
}

internal enum class RgbChannel(val label: String, private val shift: Int) {
    RED("红", 16), GREEN("绿", 8), BLUE("蓝", 0);

    fun value(color: Int) = color ushr shift and 255
    fun replace(color: Int, value: Int): Int {
        require(value in 0..255)
        return (color and (255 shl shift).inv()) or (value shl shift)
    }
}

internal enum class SwatchResult { ADDED, EXISTING, FULL }

/** The palette stores opaque RGB. Opacity and highlighter blending belong to the brush. */
internal class InkPalette(private val prefs: SharedPreferences) : Closeable {
    companion object {
        const val LIMIT = 24
        private const val KEY = "customInkColors"
    }

    var custom by mutableStateOf(read())
        private set
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == KEY || key == null) custom = read()
    }

    init { prefs.registerOnSharedPreferenceChangeListener(listener) }
    override fun close() = prefs.unregisterOnSharedPreferenceChangeListener(listener)

    private fun read() = (prefs.all[KEY] as? String).orEmpty().splitToSequence(',')
        .mapNotNull(::parseRgb).filterNot { c -> builtInInks.any { it.color == c } }
        .distinct().take(LIMIT).toList()

    private fun save(colors: List<Int>) {
        prefs.edit { putString(KEY, colors.joinToString(",", transform = ::rgbHex)) }
        custom = colors
    }

    fun contains(color: Int) = color in custom || builtInInks.any { it.color == color }

    fun add(color: Int): SwatchResult {
        require(color ushr 24 == 255)
        if (contains(color)) return SwatchResult.EXISTING
        if (custom.size >= LIMIT) return SwatchResult.FULL
        save(custom + color)
        return SwatchResult.ADDED
    }

    fun remove(color: Int) {
        if (color in custom) save(custom - color)
    }
}
