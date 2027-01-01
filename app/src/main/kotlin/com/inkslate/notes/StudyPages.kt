package com.inkslate.notes

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.inkslate.pdf.PageRange

internal enum class PageFilter(val label: String) {
    ALL("全部"), BOOKMARKED("仅书签"), ANNOTATED("仅批注")
}

internal fun OpenDocument.filtered(filter: PageFilter): List<Int> = pages.indices.filter { i ->
    when (filter) {
        PageFilter.ALL -> true
        PageFilter.BOOKMARKED -> pages[i].bookmarked
        PageFilter.ANNOTATED -> pages[i].id in annotations
    }
}

@Composable internal fun AnnotationStatus(index: PageAnnotations) {
    val error = index.error
    if (error == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        Text("正在整理批注页…",style=MaterialTheme.typography.bodySmall)
    } else {
        Text(error,color=MaterialTheme.colorScheme.error)
        TextButton(onClick=index::start) { Text("重试读取批注") }
    }
}

@Composable internal fun TapeOption(keep: Boolean,change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(keep,role=Role.Checkbox,onValueChange=change)
        .padding(16.dp),verticalAlignment=Alignment.CenterVertically) {
        Checkbox(keep,null)
        Text("保留复习遮挡胶带（导出挖空卷）",Modifier.padding(start=10.dp),
            style=MaterialTheme.typography.bodyMedium)
    }
    if (keep) Text("导出时全部盖住。PDF 原文仍可提取，不能用于脱敏。",
        Modifier.padding(horizontal=16.dp),style=MaterialTheme.typography.bodySmall)
}

private enum class Scope { ALL, MARKED, CUSTOM }

@Composable internal fun ExportOptions(model: NotebookModel,close: () -> Unit,back: () -> Unit,
                                       launch: (ExportRequest) -> Unit) {
    val doc = model.document ?: return
    val session = model.rich ?: return
    val page = doc.pages.getOrNull(model.index) ?: return
    val notes = doc.annotations
    val total = doc.pages.size
    var scope by rememberSaveable(model.paneId) { mutableStateOf(Scope.ALL) }
    var input by rememberSaveable(model.paneId) { mutableStateOf("") }
    var keepTape by rememberSaveable(model.paneId) { mutableStateOf(false) }
    var originalOnly by rememberSaveable(model.paneId) { mutableStateOf(false) }
    DisposableEffect(session) {
        session.exportPicker = true
        onDispose { session.exportPicker = false }
    }
    LaunchedEffect(notes) { notes.start() }
    val marked by remember(doc) {
        derivedStateOf { doc.pages.count { it.bookmarked || it.id in notes } }
    }
    val range = remember(input,total) { runCatching { PageRange.parse(input,total) } }
    val allowed = when (scope) {
        Scope.ALL -> total > 0
        Scope.MARKED -> notes.ready && marked > 0
        Scope.CUSTOM -> range.isSuccess
    }
    fun export(kind: Output) {
        if (model.busy || model.document !== doc || kind == Output.VECTOR && !allowed) return
        val subset = if (kind != Output.VECTOR || scope == Scope.ALL) null
            else PageSubset.of(doc,if (scope == Scope.CUSTOM) range.getOrThrow() else null)
        launch(ExportRequest(kind,doc.book.id,page.id,keepTape,subset,kind == Output.VECTOR && originalOnly))
    }
    Dialog(onDismissRequest=back,properties=DialogProperties(usePlatformDefaultWidth=false)) {
        Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding(),contentAlignment=Alignment.Center) {
            Spacer(Modifier.matchParentSize().clickable { close() })
            Surface(Modifier.padding(16.dp).widthIn(max=416.dp).fillMaxWidth(),
                shape=MaterialTheme.shapes.extraLarge,tonalElevation=6.dp) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal=8.dp,vertical=12.dp)) {
                    Row(Modifier.fillMaxWidth().padding(start=16.dp),verticalAlignment=Alignment.CenterVertically) {
                        Text("导出配置",Modifier.weight(1f),style=MaterialTheme.typography.titleLarge)
                        Action(Icons.Default.Close,"关闭菜单",click=close)
                    }
                    Text("PDF 页码范围",Modifier.padding(start=16.dp,top=8.dp),color=MaterialTheme.colorScheme.primary,
                        style=MaterialTheme.typography.titleSmall)
                    Column(Modifier.selectableGroup()) {
                        for (item in Scope.entries) {
                            val enabled = item != Scope.MARKED || notes.ready && marked > 0
                            Row(Modifier.fillMaxWidth().selectable(scope==item,enabled=enabled,role=Role.RadioButton) {
                                scope=item
                            }.heightIn(min=48.dp).padding(horizontal=16.dp),verticalAlignment=Alignment.CenterVertically) {
                                RadioButton(scope==item,null,enabled=enabled)
                                Text(when (item) {
                                    Scope.ALL -> "全部页面 · $total 页"
                                    Scope.MARKED -> "仅书签与有批注的页面" + if (notes.ready) " · $marked 页" else ""
                                    Scope.CUSTOM -> "自定义页码范围"
                                },Modifier.padding(start=12.dp),style=MaterialTheme.typography.bodyMedium,
                                    color=if (enabled) LocalContentColor.current else MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (item == Scope.MARKED) Column(Modifier.padding(horizontal=16.dp),
                                verticalArrangement=Arrangement.spacedBy(12.dp)) {
                                if (!notes.ready) AnnotationStatus(notes)
                                else if (marked == 0) Text("暂无书签或批注，可先标记页面",
                                    style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    if (scope == Scope.CUSTOM) {
                        val hint = range.exceptionOrNull()?.message
                        OutlinedTextField(input,{ input=it },Modifier.fillMaxWidth().padding(horizontal=16.dp),
                            label={ Text("页码，例如 1-5, 12, 18-25") },isError=hint!=null,singleLine=true,
                            supportingText={ Text(hint ?: "共 ${range.getOrThrow().count} 页，按文档顺序导出") })
                    }
                    if (doc.book.type == PDF_DOCUMENT) {
                        Row(Modifier.fillMaxWidth().toggleable(originalOnly,role=Role.Checkbox) { originalOnly=it }
                            .padding(horizontal=16.dp).heightIn(min=48.dp),verticalAlignment=Alignment.CenterVertically) {
                            Checkbox(originalOnly,null)
                            Text("仅导出原 PDF 区域（忽略留白）",Modifier.padding(start=10.dp),
                                style=MaterialTheme.typography.bodyMedium)
                        }
                    }
                    TapeOption(keepTape) { keepTape=it }
                    Button({ export(Output.VECTOR) },Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=8.dp),
                        enabled=!model.busy && allowed) { Text(Output.VECTOR.label) }
                    HorizontalDivider(Modifier.padding(vertical=6.dp))
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal=8.dp)) {
                        for (kind in listOf(Output.PAGE,Output.STRIP)) {
                            TextButton({ export(kind) },enabled=!model.busy) { Text(kind.label) }
                        }
                    }
                    TextButton(onClick=back,modifier=Modifier.padding(start=8.dp)) { Text("返回更多") }
                }
            }
        }
    }
}
