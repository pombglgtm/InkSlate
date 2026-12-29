package com.inkslate.notes

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.inkslate.storage.DocumentEntity

internal class BackupActions(val save: (DocumentEntity?) -> Unit,val restore: () -> Unit)
internal val LocalBackup = staticCompositionLocalOf<BackupActions?> { null }

@Composable internal fun WorkspaceUi(space: Workspace) {
    val home = space.home
    val current = space.current
    val model = current ?: home
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    val save = rememberLauncherForActivityResult(CreateDocument("application/zip")) { uri ->
        val request = pending
        pending = null
        if (uri != null && request != null) space.backup(uri,request.ifEmpty { null })
    }
    val open = rememberLauncherForActivityResult(OpenDocument()) { it?.let(space::restore) }
    val backup = remember(space) {
        BackupActions({ doc ->
            if (pending == null) {
                pending = doc?.id ?: ""
                try { save.launch((doc?.title ?: "InkSlate-整库")+".zip") }
                catch (_: Exception) { pending=null; home.message="无法打开文件选择器" }
            }
        },{ try { open.launch(arrayOf("application/zip")) }
            catch (_: Exception) { home.message="无法打开文件选择器" } })
    }
    val export = rememberExportLauncher(model)
    CompositionLocalProvider(LocalBackup provides backup) {
        if (current == null) key(home.host.store.generation) { Shelf(home) }
        else Editor(current,requireNotNull(current.book),current.life,export)
    }
    val notice = (listOf(home,model)+space.visible).firstOrNull { it.notice != null }
    Box(Modifier.fillMaxSize()) {
        if (model.busy || home.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        val job = listOf(home,model).find { it.progress != null }
        if (job != null && space.confirmRestore == null) AlertDialog(onDismissRequest={},title={ Text(job.progress.orEmpty()) },
            text={ LinearProgressIndicator(Modifier.fillMaxWidth()) },
            confirmButton={ if (job.progress != "正在恢复书库") TextButton(job::cancelTransfer) { Text("取消") } })
        notice?.notice?.let {
            Snackbar(Modifier.align(Alignment.BottomCenter).padding(16.dp),action={
                TextButton(notice::dismissNotice) { Text("知道了") }
            }) { Text(it) }
        }
    }
    space.confirmRestore?.let { decision ->
        AlertDialog({ decision.complete(false) },title={ Text("确认替换整个书库？") },
            text={ Text("已校验这份整库备份。恢复将关闭所有标签，替换当前书库和回收站。此操作无法撤销。") },
            confirmButton={ TextButton({ decision.complete(true) }) { Text("替换并恢复") } },
            dismissButton={ TextButton({ decision.complete(false) }) { Text("取消") } })
    }
    val request = space.capture
    if (space.choosing || request != null) {
        val docs by home.notebooks.collectAsStateWithLifecycle(emptyList())
        val choices = docs.filter { it.id != space.active && (request == null || it.type != PDF_DOCUMENT) }
        fun dismiss() { space.choosing=false; space.capture=null }
        AlertDialog(::dismiss,title={ Text(if (request == null) "选择另一本文档" else "发送摘录到笔记") },
            text={
                LazyColumn {
                    items(choices,key={it.id}) { doc ->
                        TextButton({
                            dismiss()
                            if (request == null) home.action { space.show(doc,true) } else space.deliver(request,doc)
                        }) { Text(doc.title + if (doc.id in space.tabs) " · 已打开" else "") }
                    }
                }
            },confirmButton={ TextButton({ dismiss(); space.createNote(request) }) {
                Text(if (request == null) "新建笔记" else "新建摘录笔记")
            } },dismissButton={ TextButton(::dismiss) { Text("取消") } })
    }
}

@Composable internal fun TabBar(space: Workspace,modifier: Modifier = Modifier) {
    Row(modifier.horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically) {
        for (id in space.order) key(id) {
            val doc = requireNotNull(space.tabs[id]?.book)
            val active = id == space.active
            Surface(shape=RoundedCornerShape(12.dp),color=when {
                active -> MaterialTheme.colorScheme.primaryContainer
                id == space.left || id == space.right -> MaterialTheme.colorScheme.secondaryContainer
                else -> MaterialTheme.colorScheme.surfaceContainer
            },modifier=Modifier.padding(horizontal=3.dp)) {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Text(doc.title,Modifier.clickable { space.home.open(doc) }.widthIn(max=144.dp)
                        .padding(start=12.dp,top=9.dp,bottom=9.dp),maxLines=1,overflow=TextOverflow.Ellipsis,
                        style=MaterialTheme.typography.labelLarge)
                    IconButton({ space.closeTab(id) },Modifier.size(36.dp)) {
                        Icon(Icons.Default.Close,"关闭标签 ${doc.title}",Modifier.size(16.dp))
                    }
                }
            }
        }
    }
}

@Composable internal fun PaneRow(model: NotebookModel,modifier: Modifier,content: @Composable (NotebookModel) -> Unit) {
    val space = model.desk
    val views = space?.visible ?: listOf(model)
    var width by remember { mutableIntStateOf(1) }
    Row(modifier.onSizeChanged { width = it.width.coerceAtLeast(1) }) {
        for ((index,view) in views.withIndex()) key(view) {
            if (index == 1 && space != null) {
                Box(Modifier.width(16.dp).fillMaxHeight().background(MaterialTheme.colorScheme.surfaceContainer)
                    .draggable(rememberDraggableState { delta -> space.resize(space.ratio+delta/width) },
                        Orientation.Horizontal,onDragStarted={ views.forEach { it.life.finishInput() } }),
                    contentAlignment=Alignment.Center) {
                    Box(Modifier.width(4.dp).height(54.dp).background(MaterialTheme.colorScheme.outline,RoundedCornerShape(4.dp)))
                }
            }
            val weight = if (space == null || views.size == 1) 1f else if (index == 0) space.ratio else 1f-space.ratio
            val color = if (views.size > 1 && view === model) MaterialTheme.colorScheme.primary else Color.Transparent
            Box(Modifier.weight(weight).fillMaxHeight().border(2.dp,color).padding(if (views.size > 1) 2.dp else 0.dp)) {
                content(view)
            }
        }
    }
}
