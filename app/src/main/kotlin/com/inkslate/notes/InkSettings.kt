package com.inkslate.notes

import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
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
import java.io.Closeable

/** Per-window Compose state, shared on disk. Palm rejection is not a visual preference. */
internal class InkSettings(private val prefs: SharedPreferences) : Closeable {
    private companion object { const val HOVER = "showStylusHover" }

    private fun readHover() = prefs.all[HOVER] as? Boolean ?: false

    var showHover by mutableStateOf(readHover())
        private set

    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == HOVER || key == null) showHover = readHover()
    }

    init { prefs.registerOnSharedPreferenceChangeListener(listener) }
    override fun close() = prefs.unregisterOnSharedPreferenceChangeListener(listener)

    fun changeHover(enabled: Boolean) {
        prefs.edit { putBoolean(HOVER, enabled) }
        showHover = enabled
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
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text("完成") } }
    )
}
