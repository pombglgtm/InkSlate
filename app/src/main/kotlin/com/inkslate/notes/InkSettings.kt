package com.inkslate.notes

import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import com.inkslate.canvas.*
import com.inkslate.pdf.PdfNight
import com.inkslate.pdf.PdfQuality
import com.inkslate.storage.PageEntity
import com.inkslate.storage.ShelfOrder
import java.io.Closeable

internal enum class SplitOrientation(val action: String) {
    HORIZONTAL("切换上下分屏"), VERTICAL("切换左右分屏");
    fun other() = if (this == HORIZONTAL) VERTICAL else HORIZONTAL
}

internal enum class SideAction(val title: String) {
    ERASE("切换橡皮擦"), SELECT("切换套索"), PREVIOUS("切换上一笔刷")
}

internal data class TapePreset(val width: Float = 30f,val color: Int = 0xff51bbae.toInt(),
                               val style: TapeStyle = TapeStyle.SOLID) {
    companion object {
        val widths = listOf(18f,30f,46f)
        val colors = linkedMapOf(0xff51bbae.toInt() to "薄荷",0xff75a9ec.toInt() to "海盐",
            0xffffbc70.toInt() to "杏黄",0xffa094dc.toInt() to "紫藤")
    }
}

/** Per-window Compose state, shared on disk. Palm rejection is not a visual preference. */
internal class InkSettings(private val prefs: SharedPreferences,
                           private val penChanged: (PenBox) -> Unit = {}) : Closeable {
    private companion object {
        const val EXCERPTS = "excerptFrames"
        const val ORIENTATION = "splitOrientation"
        const val TAP_HISTORY = "tapHistory"
        const val ORDER = "shelfOrder"
        const val HOVER = "showStylusHover"
        const val QUALITY = "pdfQuality"
        const val NIGHT = "pdfNight"
        const val RADIUS = "eraserRadius"
        const val MARKERS = "highlighterOnly"
        const val HOLD = "holdToShape"
        const val STRAIGHT = "highlighterStraighten"
        const val STABILIZER = "stabilizer"
        const val SCRIBBLE = "scribbleErase"
        const val TAPE_WIDTH = "tape.width"
        const val TAPE_COLOR = "tape.color"
        const val TAPE_STYLE = "tape.style"
        const val DARK = "dark"
        const val DOCK = "dock"
        const val STYLUS = "stylusOnly"
        const val ACTIVE = "brush.active"
        const val PREVIOUS = "brush.previous"
        const val FAVORITES = "favorites"
        const val QUICK = "quickColors"
        val defaultColors = listOf(0,2,4,10).map { builtInInks[it].color }
    }

    // One preference per document so an interrupted write cannot pair an old ID with a new ordinal.
    private fun position(doc: String) = try { prefs.getString("reading.$doc",null) }
        catch (_: ClassCastException) { null }

    fun lastPage(doc: String,pages: List<PageEntity>): Int {
        if (pages.isEmpty()) return 0
        val saved = position(doc) ?: return 0
        val id = saved.substringAfter(':',"")
        val ordinal = saved.substringBefore(':').toIntOrNull() ?: return 0
        if (id.isEmpty()) return 0
        return pages.indexOfFirst { it.id == id }.takeIf { it >= 0 } ?: ordinal.coerceIn(pages.indices)
    }

    fun rememberPage(row: PageEntity,index: Int) {
        val value = "$index:${row.id}"
        if (position(row.documentId) != value) prefs.edit { putString("reading.${row.documentId}",value) }
    }

    fun forgetPages(removed: List<String>) {
        if (removed.isNotEmpty()) prefs.edit {
            for (id in removed) { remove("reading.$id"); remove("continuous.$id") }
        }
    }

    // Keep slot order (including duplicates) and reject partial/corrupt lists as a unit.
    private fun readQuickColors(): List<Int> {
        val value = prefs.all[QUICK] as? String ?: return defaultColors
        val entries = value.split(',',limit=defaultColors.size+1)
        if (entries.size != defaultColors.size) return defaultColors
        return entries.map { parseRgb(it) ?: return defaultColors }
    }

    var quickColors by mutableStateOf(readQuickColors())
        private set

    fun setQuickColor(index: Int,color: Int) {
        val colors = readQuickColors().toMutableList()
        colors[index] = color
        prefs.edit { putString(QUICK,colors.joinToString(",",transform=::rgbHex)) }
    }
    fun resetQuickColors() { prefs.edit { remove(QUICK) } }

    private fun readOrientation() = SplitOrientation.entries.find { it.name == prefs.all[ORIENTATION] }
        ?: SplitOrientation.HORIZONTAL
    var splitOrientation by mutableStateOf(readOrientation())
        private set
    fun changeOrientation(value: SplitOrientation) { prefs.edit { putString(ORIENTATION,value.name) } }
    var showExcerptFrames by mutableStateOf(prefs.all[EXCERPTS] as? Boolean ?: true)
        private set
    fun changeExcerptFrames(enabled: Boolean) { prefs.edit { putBoolean(EXCERPTS,enabled) } }

    private fun readOrder() = ShelfOrder.entries.find { it.name == prefs.all[ORDER] } ?: ShelfOrder.MODIFIED
    var shelfOrder by mutableStateOf(readOrder())
        private set
    fun changeOrder(value: ShelfOrder) { prefs.edit { putString(ORDER,value.name) } }

    private fun readDock() = Dock.entries.find { it.name == prefs.all[DOCK] } ?: Dock.TOP
    private fun readNight() = PdfNight.entries.find { it.name == prefs.all[NIGHT] } ?: PdfNight.SMART
    var pdfNight by mutableStateOf(readNight())
        private set
    fun changePdfNight(value: PdfNight) { prefs.edit { putString(NIGHT,value.name) } }
    var dark by mutableStateOf(prefs.all[DARK] as? Boolean ?: false)
        private set
    var dock by mutableStateOf(readDock())
        private set
    fun changeDark(value: Boolean) { prefs.edit { putBoolean(DARK,value) } }
    fun changeDock(value: Dock) { prefs.edit { putString(DOCK,value.name) } }

    private fun readBrush(key: String,fallback: BrushType) =
        BrushType.entries.find { it.name == prefs.all[key] } ?: fallback

    fun remembered(type: BrushType) = decodePen(prefs.all["brush.$type"],memory=true)?.takeIf {
        it.brush == type
    } ?: type.defaultPen()

    fun previous(): Preset {
        val active = readBrush(ACTIVE,BrushType.FOUNTAIN_PEN)
        val fallback = if (active == BrushType.BALLPOINT) BrushType.FOUNTAIN_PEN else BrushType.BALLPOINT
        return remembered(readBrush(PREVIOUS,fallback).takeUnless { it == active } ?: fallback)
    }

    fun readPen() = PenBox(
        preset=remembered(readBrush(ACTIVE,BrushType.FOUNTAIN_PEN)),
        stylusOnly=prefs.all[STYLUS] as? Boolean ?: true,
        eraserRadius=(prefs.all[RADIUS] as? Float)?.takeIf {
            it in Eraser.MIN_RADIUS..Eraser.MAX_RADIUS
        } ?: Eraser.MEDIUM,
        highlighterOnly=prefs.all[MARKERS] as? Boolean ?: false,
        favorites=(prefs.all[FAVORITES] as? Set<*>)?.filterIsInstance<String>()?.sorted()
            ?.mapNotNull { decodePen(it) }?.distinct().orEmpty()
    )

    fun savePen(old: PenBox,next: PenBox) {
        if (old.preset == next.preset && old.stylusOnly == next.stylusOnly && old.favorites == next.favorites &&
            old.eraserRadius == next.eraserRadius && old.highlighterOnly == next.highlighterOnly) return
        prefs.edit {
            if (old.preset != next.preset) {
                val type = next.preset.brush
                if (type != old.preset.brush) putString(PREVIOUS,old.preset.brush.name)
                putString(ACTIVE,type.name)
                putString("brush.$type",next.preset.encodePen())
            }
            if (old.stylusOnly != next.stylusOnly) putBoolean(STYLUS,next.stylusOnly)
            if (old.eraserRadius != next.eraserRadius) putFloat(RADIUS,next.eraserRadius)
            if (old.highlighterOnly != next.highlighterOnly) putBoolean(MARKERS,next.highlighterOnly)
            if (old.favorites != next.favorites) putStringSet(FAVORITES,next.favorites.map { it.encodePen() }.toSet())
        }
    }

    private fun readSide() = SideAction.entries.find { it.name == prefs.all["stylusPrimary"] } ?: SideAction.ERASE
    var side by mutableStateOf(readSide())
        private set
    fun changeSide(value: SideAction) {
        prefs.edit { putString("stylusPrimary",value.name) }
        side = value
    }

    private fun readTapHistory() = prefs.all[TAP_HISTORY] as? Boolean ?: true
    var tapHistory by mutableStateOf(readTapHistory())
        private set
    fun changeTapHistory(enabled: Boolean) { prefs.edit { putBoolean(TAP_HISTORY,enabled) } }

    private fun readWriting() = with(prefs.all) {
        val defaults = TapePreset()
        val tape = TapePreset(
            width=(get(TAPE_WIDTH) as? Float)?.takeIf { it in TapePreset.widths } ?: defaults.width,
            color=(get(TAPE_COLOR) as? Int)?.takeIf { it in TapePreset.colors } ?: defaults.color,
            style=TapeStyle.entries.firstOrNull { it.name == get(TAPE_STYLE) } ?: defaults.style)
        WritingOptions(highlighterStraighten=get(STRAIGHT) as? Boolean ?: true,
            stabilizer=(get(STABILIZER) as? Int)?.takeIf { it in 0..2 } ?: 1,
            scribbleErase=get(SCRIBBLE) as? Boolean ?: true,tape=tape)
    }
    var writing by mutableStateOf(readWriting())
        private set
    val highlighterStraighten get() = writing.highlighterStraighten
    fun changeStraighten(enabled: Boolean) { prefs.edit { putBoolean(STRAIGHT,enabled) } }
    fun changeStabilizer(level: Int) { prefs.edit { putInt(STABILIZER,level.coerceIn(0,2)) } }
    fun changeScribble(enabled: Boolean) { prefs.edit { putBoolean(SCRIBBLE,enabled) } }
    fun changeTape(next: TapePreset) {
        prefs.edit {
            putFloat(TAPE_WIDTH,next.width)
            putInt(TAPE_COLOR,next.color)
            putString(TAPE_STYLE,next.style.name)
        }
    }

    private fun readHover() = prefs.all[HOVER] as? Boolean ?: false
    private fun readHold() = prefs.all[HOLD] as? Boolean ?: true
    private fun readQuality(): PdfQuality {
        val name = prefs.all[QUALITY]
        return PdfQuality.entries.firstOrNull { it.name == name } ?: PdfQuality.HIGH
    }

    var showHover by mutableStateOf(readHover())
        private set
    var pdfQuality by mutableStateOf(readQuality())
        private set
    var holdToShape by mutableStateOf(readHold())
        private set

    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == EXCERPTS || key == null) showExcerptFrames = prefs.all[EXCERPTS] as? Boolean ?: true
        if (key == ORIENTATION || key == null) splitOrientation = readOrientation()
        if (key == QUICK || key == null) quickColors = readQuickColors()
        if (key == ORDER || key == null) shelfOrder = readOrder()
        if (key == DARK || key == null) dark = prefs.all[DARK] as? Boolean ?: false
        if (key == DOCK || key == null) dock = readDock()
        if (key == NIGHT || key == null) pdfNight = readNight()
        if (key == null || key == STYLUS || key == FAVORITES || key == RADIUS || key == MARKERS ||
            key.startsWith("brush.")) penChanged(readPen())
        if (key == "stylusPrimary" || key == null) side = readSide()
        if (key == TAP_HISTORY || key == null) tapHistory = readTapHistory()
        if (key == HOVER || key == null) showHover = readHover()
        if (key == QUALITY || key == null) pdfQuality = readQuality()
        if (key == HOLD || key == null) holdToShape = readHold()
        if (key == null || key == STRAIGHT || key == STABILIZER || key == SCRIBBLE || key.startsWith("tape."))
            writing = readWriting()
    }

    init { prefs.registerOnSharedPreferenceChangeListener(listener) }
    override fun close() = prefs.unregisterOnSharedPreferenceChangeListener(listener)

    fun changeHover(enabled: Boolean) {
        prefs.edit { putBoolean(HOVER, enabled) }
        showHover = enabled
    }

    fun changeQuality(value: PdfQuality) {
        prefs.edit { putString(QUALITY, value.name) }
        pdfQuality = value
    }

    fun changeHold(enabled: Boolean) {
        prefs.edit { putBoolean(HOLD,enabled) }
        holdToShape = enabled
    }
}

@Composable internal fun StabilizerOptions(settings: InkSettings) {
    Text("笔锋防抖",style=MaterialTheme.typography.titleMedium)
    Row(Modifier.fillMaxWidth().selectableGroup()) {
        listOf("关闭","轻度","强力").forEachIndexed { level,name ->
            val selected = settings.writing.stabilizer == level
            Row(Modifier.weight(1f).heightIn(min=48.dp).selectable(selected,role=Role.RadioButton) {
                settings.changeStabilizer(level)
            },horizontalArrangement=Arrangement.Center,verticalAlignment=Alignment.CenterVertically) {
                RadioButton(selected,null)
                Text(name,Modifier.padding(start=4.dp))
            }
        }
    }
}

@Composable internal fun PdfNightOptions(settings: InkSettings) {
    Column(Modifier.selectableGroup()) {
        Text("PDF 深色模式",style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.primary)
        for (mode in PdfNight.entries) {
            val selected = settings.pdfNight == mode
            Row(Modifier.fillMaxWidth().heightIn(min=48.dp).selectable(selected,role=Role.RadioButton) {
                settings.changePdfNight(mode)
            },verticalAlignment=Alignment.CenterVertically) {
                RadioButton(selected,null)
                Text(if (mode == PdfNight.SMART) "智能反色（默认）" else "柔和暗膜",Modifier.padding(start=12.dp))
            }
        }
    }
}

@Composable internal fun SettingsAction(settings: InkSettings) {
    var open by rememberSaveable { mutableStateOf(false) }
    Action(Icons.Default.Settings, "设置") { open = true }
    if (open) SettingsDialog(settings) { open = false }
}

@Composable internal fun SettingsDialog(settings: InkSettings,close: () -> Unit) {
    var help by rememberSaveable { mutableStateOf(false) }
    if (help) {
        GestureHelp { help=false }
        return
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("设置") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("书写", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                StabilizerOptions(settings)
                Row(Modifier.fillMaxWidth().toggleable(settings.writing.scribbleErase,role=Role.Switch,
                    onValueChange=settings::changeScribble).padding(vertical=10.dp),
                    verticalAlignment=Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(end=12.dp)) {
                        Text("涂抹即擦",style=MaterialTheme.typography.titleMedium)
                        Text("用钢笔、圆珠笔或虚线笔快速来回划两趟，擦掉相交的笔迹和图形。可一次撤销。",
                            style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(settings.writing.scribbleErase,null)
                }
                Row(Modifier.fillMaxWidth()
                    .toggleable(settings.showHover, role = Role.Switch, onValueChange = settings::changeHover)
                    .padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(end = 12.dp)) {
                        Text("手写笔悬停提示", style = MaterialTheme.typography.titleMedium)
                        Text("在笔尖显示蓝色小圈。关闭后仍会防误触。", style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = settings.showHover, onCheckedChange = null)
                }
                Row(Modifier.fillMaxWidth()
                    .toggleable(settings.holdToShape,role = Role.Checkbox,onValueChange = settings::changeHold)
                    .padding(vertical = 10.dp),verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(end = 12.dp)) {
                        Text("一笔成形",style = MaterialTheme.typography.titleMedium)
                        Text("画完停笔 0.4 秒，自动规整图形。",style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Checkbox(checked = settings.holdToShape,onCheckedChange = null)
                }
                Row(Modifier.fillMaxWidth().toggleable(settings.tapHistory,role=Role.Switch,
                    onValueChange=settings::changeTapHistory).padding(vertical=10.dp),
                    verticalAlignment=Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(end=12.dp)) {
                        Text("双指轻点撤销 / 三指轻点重做",style=MaterialTheme.typography.titleMedium)
                        Text("关闭后仍可缩放、平移，也可用笔盒和键盘撤销或重做。",
                            style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(settings.tapHistory,null)
                }
                TextButton({ help=true }) { Text("手势与快捷键说明") }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Text("PDF 渲染清晰度", style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary)
                Column(Modifier.selectableGroup()) {
                    for (quality in PdfQuality.entries) {
                        val selected = quality == settings.pdfQuality
                        val (name, summary) = when (quality) {
                            PdfQuality.STANDARD -> "标准" to "1.0× · 节省内存"
                            PdfQuality.HIGH -> "高清" to "1.5× · 默认，适合日常阅读"
                            PdfQuality.ULTRA -> "超清" to "2.0× · 适合小字和精细图纸"
                        }
                        Row(Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton) {
                            settings.changeQuality(quality)
                        }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected, onClick = null)
                            Column(Modifier.padding(start = 12.dp)) {
                                Text(name, style = MaterialTheme.typography.titleMedium)
                                Text(summary, style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
                HorizontalDivider(Modifier.padding(vertical=8.dp))
                PdfNightOptions(settings)
                Row(Modifier.fillMaxWidth().toggleable(settings.showExcerptFrames,role=Role.Switch,
                    onValueChange=settings::changeExcerptFrames).padding(vertical=10.dp),
                    verticalAlignment=Alignment.CenterVertically) {
                    Text("显示原文摘录框",Modifier.weight(1f))
                    Switch(settings.showExcerptFrames,null)
                }
                HorizontalDivider(Modifier.padding(vertical=8.dp))
                Text("手写笔侧键动作",style=MaterialTheme.typography.labelLarge)
                Column(Modifier.selectableGroup()) {
                    SideAction.entries.forEach { side ->
                        Row(Modifier.fillMaxWidth().selectable(settings.side == side,role=Role.RadioButton) {
                            settings.changeSide(side)
                        }.padding(vertical=8.dp),verticalAlignment=Alignment.CenterVertically) {
                            RadioButton(settings.side == side,null)
                            Text(side.title,Modifier.padding(start=12.dp))
                        }
                    }
                }
                Text("按住侧键落笔会临时切换，悬停时单击可锁定。",style=MaterialTheme.typography.bodySmall)
                LocalBackup.current?.let { actions ->
                    HorizontalDivider(Modifier.padding(vertical=8.dp))
                    TextButton({ close(); actions.save(null) }) { Text("整库备份（导出 .zip）") }
                    TextButton({ close(); actions.restore() }) { Text("从备份恢复（导入 .zip）") }
                }
                Text("内存不足时会自动降低清晰度。仅影响屏幕显示。", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("完成") } }
    )
}
