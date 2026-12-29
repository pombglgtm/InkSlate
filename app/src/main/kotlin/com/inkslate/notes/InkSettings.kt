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
import com.inkslate.pdf.PdfQuality
import java.io.Closeable

internal enum class SideAction(val title: String) {
    ERASE("切换橡皮擦"), SELECT("切换套索"), PREVIOUS("切换上一笔刷")
}

/** Per-window Compose state, shared on disk. Palm rejection is not a visual preference. */
internal class InkSettings(private val prefs: SharedPreferences) : Closeable {
    private companion object {
        const val HOVER = "showStylusHover"
        const val QUALITY = "pdfQuality"
        const val HOLD = "holdToShape"
    }

    private fun readSide() = SideAction.entries.find { it.name == prefs.all["stylusPrimary"] } ?: SideAction.ERASE
    var side by mutableStateOf(readSide())
        private set
    fun changeSide(value: SideAction) {
        prefs.edit { putString("stylusPrimary",value.name) }
        side = value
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
        if (key == "stylusPrimary" || key == null) side = readSide()
        if (key == HOVER || key == null) showHover = readHover()
        if (key == QUALITY || key == null) pdfQuality = readQuality()
        if (key == HOLD || key == null) holdToShape = readHold()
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

@Composable internal fun SettingsAction(settings: InkSettings) {
    var open by rememberSaveable { mutableStateOf(false) }
    Action(Icons.Default.Settings, "设置") { open = true }
    if (!open) return
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text("设置") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("书写", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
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
                    TextButton({ open=false; actions.save(null) }) { Text("整库备份（导出 .zip）") }
                    TextButton({ open=false; actions.restore() }) { Text("从备份恢复（导入 .zip）") }
                }
                Text("内存不足时会自动降低清晰度。仅影响屏幕显示。", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text("完成") } }
    )
}
