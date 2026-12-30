package com.inkslate.notes

import android.content.ActivityNotFoundException
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.inkslate.canvas.BackgroundMode
import com.inkslate.storage.PaperScope
import com.inkslate.storage.PaperTemplates
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal val BackgroundMode.label get() = if (this == BackgroundMode.FILL) "适配填充" else "居中留白"

@Composable private fun preview(library: PaperTemplates,name: String?): Bitmap? = key(name) {
    val image by produceState<Bitmap?>(initialValue=null) {
        if (name != null) try { value = library.preview(name) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* Unreadable templates can still be removed. */ }
    }
    image
}

@Composable internal fun PaperPicker(
    model: NotebookModel,width: Float,height: Float,creating: Boolean,initial: String?,layout: BackgroundMode,
    close: () -> Unit,deleted: (String) -> Unit = {},apply: (String,BackgroundMode,PaperScope) -> Unit
) {
    val library = model.host.templates
    val tasks = rememberCoroutineScope()
    var templates by remember { mutableStateOf(emptyList<String>()) }
    var selected by rememberSaveable { mutableStateOf(initial) }
    var mode by rememberSaveable { mutableStateOf(layout) }
    var scope by rememberSaveable { mutableStateOf(PaperScope.PAGE) }
    var pending by remember { mutableStateOf(true) }
    var removing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    suspend fun reload(action: suspend () -> Unit = {}) {
        pending = true
        error = null
        try {
            action()
            templates = library.names()
            if (selected !in templates) selected = templates.firstOrNull()
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "底图读取失败，请重试" }
        catch (_: OutOfMemoryError) { error = "内存不足，试试更小的图片" }
        finally { pending = false }
    }

    LaunchedEffect(library) { reload() }
    val import = rememberLauncherForActivityResult(OpenDocument()) { uri ->
        if (uri != null) tasks.launch {
            reload {
                selected = library.import {
                    checkNotNull(model.host.contentResolver.openInputStream(uri)) { "无法打开图片" }
                }.name
            }
        }
    }
    val image = preview(library,selected)
    val active = !pending && !model.busy
    Dialog(onDismissRequest={ if (removing) removing=false else close() },
        properties=DialogProperties(usePlatformDefaultWidth=false)) {
        Box(Modifier.fillMaxSize().safeDrawingPadding().padding(12.dp),contentAlignment=Alignment.Center) {
            Surface(Modifier.widthIn(max=508.dp).fillMaxWidth().heightIn(max=680.dp),
                shape=MaterialTheme.shapes.extraLarge,tonalElevation=6.dp) {
                Column(Modifier.padding(horizontal=18.dp,vertical=12.dp)) {
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                        Text("自定义底图",Modifier.weight(1f),style=MaterialTheme.typography.titleLarge)
                        Action(Icons.Default.Close,"关闭底图库",click=close)
                    }
                    Column(Modifier.weight(1f,fill=false).verticalScroll(rememberScrollState()),
                        verticalArrangement=Arrangement.spacedBy(8.dp)) {
                        Row(Modifier.horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically) {
                            FilledTonalButton({
                                try { import.launch(arrayOf("image/*")) }
                                catch (_: ActivityNotFoundException) { error = "未找到可用的图片选择器" }
                            },enabled=active && !removing) {
                                Icon(Icons.Default.Add,null)
                                Text("导入图片")
                            }
                            Spacer(Modifier.width(12.dp))
                            if (selected != null) TextButton({ removing=true },enabled=active && !removing) {
                                Text("删除模板",color=MaterialTheme.colorScheme.error)
                            }
                        }
                        error?.let { Text(it,color=MaterialTheme.colorScheme.error) }
                        if (pending) LinearProgressIndicator(Modifier.fillMaxWidth())
                        else if (templates.isEmpty()) Text("导入一张图片，就能在不同笔记里重复使用。")
                        if (removing) {
                            Text("从模板库删除这张底图？已应用到笔记中的副本会保留。")
                            Row {
                                TextButton({removing=false}) { Text("取消") }
                                TextButton({
                                    removing = false
                                    val name = selected ?: return@TextButton
                                    tasks.launch { reload { library.delete(name); deleted(name) } }
                                },enabled=active) { Text("确认删除",color=MaterialTheme.colorScheme.error) }
                            }
                        }
                        if (templates.isNotEmpty()) {
                            LazyRow(horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                                itemsIndexed(templates,key={ _,name -> name }) { i,name ->
                                    val item = preview(library,name)
                                    val shape = MaterialTheme.shapes.medium
                                    val border = if (name == selected) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.outlineVariant
                                    Box(Modifier.size(88.dp,66.dp).clip(shape)
                                        .border(if (name == selected) 3.dp else 1.dp,border,shape)
                                        .clickable(enabled=active && !removing) { selected=name }
                                        .semantics { contentDescription="底图 ${i+1}" }.padding(5.dp),
                                        contentAlignment=Alignment.Center) {
                                        if (item != null) Image(item.asImageBitmap(),null,Modifier.fillMaxSize())
                                        else Icon(Icons.Default.Image,null)
                                    }
                                }
                            }
                            Box(Modifier.fillMaxWidth().height(152.dp).background(
                                MaterialTheme.colorScheme.surfaceContainerHighest,MaterialTheme.shapes.medium),
                                contentAlignment=Alignment.Center) {
                                val scale = 136f / maxOf(1f,width,height)
                                if (image != null) Image(image.asImageBitmap(),"底图预览",
                                    Modifier.size((width*scale).dp,(height*scale).dp).background(Color(0xfffffefa)),
                                    contentScale=if (mode == BackgroundMode.FILL) ContentScale.Crop else ContentScale.Fit)
                                else if (!pending) Text("暂无预览",style=MaterialTheme.typography.bodyMedium)
                            }
                            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                BackgroundMode.entries.forEach { option ->
                                    FilterChip(mode==option,{ mode=option },{ Text(option.label) })
                                }
                            }
                            Text(if (mode == BackgroundMode.FILL) "等比铺满纸张，裁去超出部分。" else "保留完整图片，在纸张中居中显示。",
                                style=MaterialTheme.typography.bodySmall)
                            if (!creating) {
                                HorizontalDivider()
                                Text("应用范围",style=MaterialTheme.typography.labelLarge)
                                Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                                    for ((option,label) in listOf(PaperScope.PAGE to "本页",
                                        PaperScope.PAGE_AND_DEFAULT to "本页及新页",PaperScope.ALL to "整本")) {
                                        FilterChip(scope==option,{ scope=option },{ Text(label) })
                                    }
                                }
                                if (scope == PaperScope.ALL) Text("替换全部笔记页的模板，后续新页也会沿用。原 PDF 页保持不变。",
                                    color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth().padding(top=8.dp),horizontalArrangement=Arrangement.End) {
                        TextButton(close) { Text("返回") }
                        Spacer(Modifier.width(8.dp))
                        Button({ selected?.let { apply(it,mode,scope) } },
                            enabled=active && !removing && image != null && selected in templates) {
                            Text(if (creating) "选用底图" else if (scope == PaperScope.ALL) "替换整本底图" else "应用底图")
                        }
                    }
                }
            }
        }
    }
}
