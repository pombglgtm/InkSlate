package com.inkslate.notes

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlin.math.roundToInt

/** No editor, page, or brush dependency. A caller may provide an extra control such as pen width. */
@Composable internal fun InkColorPicker(
    title: String, initial: Int, palette: InkPalette,
    dismiss: () -> Unit, pick: (Int) -> Unit,
    saveToPalette: Boolean = true,
    controls: @Composable () -> Unit = {}
) {
    var mixing by rememberSaveable { mutableStateOf(false) }
    var removing by rememberSaveable { mutableStateOf(false) }
    // A second window can remove the last swatch while this dialog is open.
    LaunchedEffect(palette.custom.isEmpty()) {
        if (palette.custom.isEmpty()) removing = false
    }
    fun choose(color: Int) {
        pick(color)
        dismiss()
    }
    fun back() {
        when {
            mixing -> mixing = false
            removing -> removing = false
            else -> dismiss()
        }
    }
    Dialog(onDismissRequest = ::back, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.imePadding().padding(12.dp).widthIn(max = 344.dp).fillMaxWidth(),
            shape = MaterialTheme.shapes.extraLarge, tonalElevation = 4.dp) {
            key(mixing) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp, 12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(if (mixing && saveToPalette) "自定义颜色" else title, Modifier.weight(1f),
                            style = MaterialTheme.typography.titleLarge)
                        IconButton(onClick = dismiss) { Icon(Icons.Default.Close, "关闭取色器") }
                    }
                    if (mixing) {
                        ColorMixer(initial, palette.takeIf { saveToPalette }, { mixing = false }, ::choose)
                    } else {
                        controls()
                        Swatches(builtInInks, initial, removing = false, ::choose)
                        HorizontalDivider(Modifier.padding(vertical = 6.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("自定义  ${palette.custom.size}/${InkPalette.LIMIT}", Modifier.weight(1f),
                                style = MaterialTheme.typography.labelLarge)
                            if (palette.custom.isNotEmpty()) {
                                TextButton(onClick = { removing = !removing }) { Text(if (removing) "完成" else "删除") }
                            }
                        }
                        if (removing) Text("点按要移除的颜色，已有笔迹和收藏会保留",
                            style = MaterialTheme.typography.bodySmall)
                        Swatches(palette.custom.map { InkSwatch("自定义", it) }, initial, removing) { color ->
                            if (removing) {
                                palette.remove(color)
                                if (palette.custom.isEmpty()) removing = false
                            } else choose(color)
                        }
                        if (!removing) OutlinedButton(onClick = { mixing = true }, modifier = Modifier.fillMaxWidth()) {
                            Text("调色与输入色值")
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun Swatches(
    colors: List<InkSwatch>, current: Int, removing: Boolean, pick: (Int) -> Unit
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val count = (maxWidth / 48.dp).toInt().coerceIn(1, 5)
        Column {
            for (row in colors.chunked(count)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    for ((name, argb) in row) {
                        val tint = Color(argb)
                        val checked = current == argb
                        val label = (if (removing) "删除" else "") + name + " " + rgbHex(argb)
                        IconButton(onClick = { pick(argb) }, modifier = Modifier.semantics {
                            contentDescription = label
                            selected = checked
                        }) {
                            Box(Modifier.size(32.dp).background(tint, CircleShape)
                                .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape),
                                contentAlignment = Alignment.Center) {
                                if (removing || checked) Icon(
                                    if (removing) Icons.Default.DeleteOutline else Icons.Default.Check,
                                    null, Modifier.size(19.dp), tint = if (tint.luminance() > .4f) Color.Black else Color.White)
                            }
                        }
                    }
                    repeat(count - row.size) { Spacer(Modifier.size(48.dp)) }
                }
            }
        }
    }
}

@Composable private fun ColorMixer(
    initial: Int, palette: InkPalette?, back: () -> Unit, choose: (Int) -> Unit
) {
    var color by rememberSaveable { mutableIntStateOf(initial or 0xff000000.toInt()) }
    var text by rememberSaveable { mutableStateOf(rgbHex(color)) }
    val initialHsv = remember { rgbToHsv(color) }
    var hue by rememberSaveable { mutableFloatStateOf(initialHsv.hue) }
    var saturation by rememberSaveable { mutableFloatStateOf(initialHsv.saturation) }
    var brightness by rememberSaveable { mutableFloatStateOf(initialHsv.value) }
    fun update() {
        color = hsvToRgb(Hsv(hue,saturation,brightness))
        text = rgbHex(color)
    }
    val valid = parseRgb(text) != null
    val existing = palette?.contains(color) == true
    val full = palette != null && !existing && palette.custom.size >= InkPalette.LIMIT
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(58.dp).background(Color(color), MaterialTheme.shapes.medium)
            .border(1.dp, MaterialTheme.colorScheme.outline, MaterialTheme.shapes.medium)
            .semantics { contentDescription = "颜色预览 ${rgbHex(color)}" })
        Spacer(Modifier.width(12.dp))
        OutlinedTextField(text, {
            text = it.take(64)
            parseRgb(text)?.let { parsed ->
                color = parsed
                val hsv = rgbToHsv(parsed)
                if (hsv.saturation > 0f) hue = hsv.hue
                saturation = hsv.saturation
                brightness = hsv.value
            }
        }, Modifier.weight(1f), label = { Text("#RRGGBB") }, singleLine = true, isError = !valid,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii))
    }
    if (!valid) Text("请输入 # 和 6 位十六进制数字，例如 #3689EF", color = MaterialTheme.colorScheme.error)
    Spacer(Modifier.height(14.dp))
    val tint = Color(hsvToRgb(Hsv(hue,1f,1f)))
    Canvas(Modifier.fillMaxWidth().height(164.dp).semantics { contentDescription = "饱和度与明度" }
        .pointerInput(Unit) {
            fun pick(point: Offset) {
                saturation = (point.x / size.width).coerceIn(0f,1f)
                brightness = 1f - (point.y / size.height).coerceIn(0f,1f)
                update()
            }
            awaitEachGesture {
                val down = awaitFirstDown()
                down.consume()
                pick(down.position)
                drag(down.id) { it.consume(); pick(it.position) }
            }
        }) {
        drawRect(Brush.horizontalGradient(listOf(Color.White,tint)))
        drawRect(Brush.verticalGradient(listOf(Color.Transparent,Color.Black)))
        val center = Offset(size.width*saturation,size.height*(1-brightness))
        drawCircle(Color.Black,8.dp.toPx(),center,style=Stroke(4.dp.toPx()))
        drawCircle(Color.White,8.dp.toPx(),center,style=Stroke(2.dp.toPx()))
    }
    val rainbow = remember { Brush.horizontalGradient((0..6).map { Color(hsvToRgb(Hsv(it*60f,1f,1f))) }) }
    val slider = rememberSliderState(value=hue, trackRange=0f..360f)
    SideEffect { slider.value = hue }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("色相")
        Box(Modifier.weight(1f).padding(horizontal=8.dp),contentAlignment=Alignment.Center) {
            Spacer(Modifier.fillMaxWidth().height(12.dp).background(rainbow,CircleShape))
            Slider(slider,{ hue = it; update() },Modifier.semantics { contentDescription = "色相滑块" },
                colors=SliderDefaults.colors(activeTrackColor=Color.Transparent,inactiveTrackColor=Color.Transparent))
        }
        Text("${hue.roundToInt()}°", Modifier.width(42.dp))
    }
    if (valid && full) Text("已保存 ${InkPalette.LIMIT} 色，请返回色板删除一项后再添加",
        color = MaterialTheme.colorScheme.error)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(onClick = back) { Text("返回色板") }
        Button(enabled = valid && !full, onClick = {
            val rgb = parseRgb(text) ?: return@Button
            if (palette?.add(rgb) != SwatchResult.FULL) choose(rgb)
        }) { Text(if (existing) "使用" else "保存并使用") }
    }
}
