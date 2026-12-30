package com.inkslate.notes

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

private enum class Guide(val label: String) { TOUCH("触控手势"), PEN("手写笔"), KEYS("外接键盘") }

@Composable internal fun GestureHelp(close: () -> Unit) {
    var section by rememberSaveable { mutableStateOf(Guide.TOUCH) }
    Dialog(onDismissRequest=close,properties=DialogProperties(usePlatformDefaultWidth=false)) {
        Box(Modifier.fillMaxSize().safeDrawingPadding().padding(12.dp),contentAlignment=Alignment.Center) {
            Surface(Modifier.widthIn(max=520.dp).fillMaxWidth().heightIn(max=700.dp),
                shape=MaterialTheme.shapes.extraLarge,tonalElevation=6.dp) {
                Column(Modifier.padding(horizontal=18.dp,vertical=12.dp)) {
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        Text("手势与快捷键说明",Modifier.weight(1f),style=MaterialTheme.typography.titleLarge)
                        Action(Icons.Default.Close,"返回设置",click=close)
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                        Guide.entries.forEach { tab ->
                            FilterChip(section==tab,{ section=tab },{ Text(tab.label) })
                        }
                    }
                    key(section) {
                        Column(Modifier.weight(1f,fill=false).verticalScroll(rememberScrollState()).padding(vertical=8.dp),
                            verticalArrangement=Arrangement.spacedBy(12.dp)) {
                            when (section) {
                                Guide.TOUCH -> {
                                    Hint("撤销与重做","双指轻点撤销，三指轻点重做。容易误触时，可在设置里关闭这组手势。")
                                    Hint("缩放与平移","双指张合调整比例，同时拖动可以移动画布。分页笔记和 PDF 可点缩放百分比复位。")
                                    Hint("编辑文本","双击已有的文本框，修改文字和卡片样式。")
                                    Hint("旋转选区","拖动选框顶部的圆形把手。每隔 45° 有一个磁吸角度，进入 ±4° 范围后自动对齐。")
                                }
                                Guide.PEN -> {
                                    Hint("侧键模式","在设置里选择橡皮擦、套索或上一笔刷。")
                                    Hint("短按切换","笔尖悬停时单击侧键，可锁定所选工具。再按一次可切回。")
                                    Hint("长按临时使用","按住侧键再落笔，抬笔后恢复原工具。橡皮模式下，悬停长按只预览擦除范围。")
                                    Hint("一笔成形","开启后，一笔画完图形，停笔 400 毫秒后抬笔确认。")
                                }
                                Guide.KEYS -> {
                                    Text("操作当前窗格。输入文字或页码时，快捷键让给输入框。",
                                        style=MaterialTheme.typography.bodyMedium)
                                    HorizontalDivider()
                                    for (command in EditorShortcut.entries) {
                                        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                                            Text(command.title,style=MaterialTheme.typography.bodyMedium)
                                            Text(command.labels,Modifier.weight(1f).padding(start=8.dp),
                                                style=MaterialTheme.typography.titleSmall,textAlign=TextAlign.End,
                                                color=MaterialTheme.colorScheme.primary)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun Hint(title: String,summary: String) {
    Column(verticalArrangement=Arrangement.spacedBy(3.dp)) {
        Text(title,style=MaterialTheme.typography.titleMedium,color=MaterialTheme.colorScheme.primary)
        Text(summary,style=MaterialTheme.typography.bodyMedium)
    }
}
