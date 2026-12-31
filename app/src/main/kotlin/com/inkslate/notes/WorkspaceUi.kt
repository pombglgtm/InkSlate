package com.inkslate.notes

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.*
import android.view.MotionEvent
import android.view.ViewTreeObserver
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.inkslate.storage.DocumentEntity
import kotlin.math.roundToInt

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
        val choices = docs.filter { it.id != current?.book?.id && (request == null || it.type != PDF_DOCUMENT) }
            .sortedBy { space.opened(it.id) == null }
        fun dismiss() { space.choosing=false; space.capture=null }
        AlertDialog(::dismiss,title={ Text(if (request == null) "选择对照文档" else "发送摘录到笔记") },
            text={
                Column {
                    if (request == null && current?.book != null) {
                        val book = checkNotNull(current.book)
                        OutlinedButton(space::switchOrientation,Modifier.fillMaxWidth(),enabled=!space.locked) {
                            Text(space.orientation.action)
                        }
                        Button({
                            dismiss()
                            home.action { space.show(book,split=true) }
                        },Modifier.fillMaxWidth()) { Text("同文档双开（对照不同页）") }
                    }
                    LazyColumn {
                        items(choices,key={it.id}) { doc ->
                            TextButton({
                                dismiss()
                                if (request == null) home.action { space.show(doc,true) } else space.deliver(request,doc)
                            }) { Text(doc.title + if (space.opened(doc.id) != null) " · 已打开" else "") }
                        }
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
            val camera = requireNotNull(space.tabs[id])
            val doc = requireNotNull(camera.book)
            val label = if (camera.document?.paired == true) "${doc.title} · ${camera.index+1}" else doc.title
            val active = id == space.active
            Surface(shape=RoundedCornerShape(12.dp),color=when {
                active -> MaterialTheme.colorScheme.primaryContainer
                id == space.left || id == space.right -> MaterialTheme.colorScheme.secondaryContainer
                else -> MaterialTheme.colorScheme.surfaceContainer
            },modifier=Modifier.padding(horizontal=3.dp)) {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Text(label,Modifier.clickable { space.activate(id) }.widthIn(max=144.dp)
                        .padding(start=12.dp,top=9.dp,bottom=9.dp),maxLines=1,overflow=TextOverflow.Ellipsis,
                        style=MaterialTheme.typography.labelLarge)
                    IconButton({ space.closeTab(id) },Modifier.size(36.dp)) {
                        Icon(Icons.Default.Close,"关闭标签 $label",Modifier.size(16.dp))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable internal fun PaneSplit(model: NotebookModel,modifier: Modifier,content: @Composable (NotebookModel) -> Unit) {
    val space = model.desk
    val views = space?.visible ?: listOf(model)
    var size by remember { mutableStateOf(IntSize.Zero) }
    val host = LocalView.current
    val bar = with(LocalDensity.current) { 16.dp.roundToPx() }
    val vertical = space?.orientation == SplitOrientation.VERTICAL
    val span = ((if (vertical) size.height else size.width)-bar).coerceAtLeast(1)
    val drag = remember(views,model,size,bar,vertical,model.immersive,space?.ratio) { DividerDrag(vertical) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(host,lifecycle,drag) {
        val observer = host.viewTreeObserver
        val listener = ViewTreeObserver.OnWindowFocusChangeListener { if (!it) drag.cancel() }
        val stop = LifecycleEventObserver { _,event -> if (event == Lifecycle.Event.ON_STOP) drag.cancel() }
        lifecycle.addObserver(stop)
        observer.addOnWindowFocusChangeListener(listener)
        onDispose {
            drag.cancel()
            lifecycle.removeObserver(stop)
            if (observer.isAlive) observer.removeOnWindowFocusChangeListener(listener)
        }
    }
    Box(modifier.onSizeChanged { if (size != it) drag.cancel(); size = it }) {
        // One composition tree for both axes. Moving the divider or rotating the split
        // only measures the same paneId-bound InkViews and their surface lifecycles.
        Layout(modifier=Modifier.fillMaxSize(),content={
            for ((index,view) in views.withIndex()) key(view.paneId) {
                if (index == 1 && space != null) {
                    Box(Modifier.background(MaterialTheme.colorScheme.surfaceContainer)
                        .pointerInteropFilter { event ->
                            if (space.visible != views || space.current !== model ||
                                (space.orientation == SplitOrientation.VERTICAL) != vertical) drag.cancel()
                            else drag.handle(event,space,span)
                            true
                        },contentAlignment=Alignment.Center) {
                        val handle = if (vertical) Modifier.size(54.dp,4.dp) else Modifier.size(4.dp,54.dp)
                        Box(handle.background(MaterialTheme.colorScheme.outline,RoundedCornerShape(4.dp)))
                    }
                }
                val color = if (views.size > 1 && view === model) MaterialTheme.colorScheme.primary else Color.Transparent
                Box(Modifier.border(2.dp,color).padding(if (views.size > 1) 2.dp else 0.dp)) { content(view) }
            }
        }) { children,bounds ->
            val width = bounds.maxWidth
            val height = bounds.maxHeight
            val length = if (vertical) height else width
            val grip = if (children.size==3) minOf(bar,length) else 0
            val first = if (children.size==3) ((length-grip)*(space?.ratio ?: .5f)).roundToInt() else length
            val measured = children.mapIndexed { i,child ->
                val extent = when (i) { 0 -> first; 1 -> grip; else -> length-grip-first }
                child.measure(if (vertical) Constraints.fixed(width,extent) else Constraints.fixed(extent,height))
            }
            layout(width,height) {
                var start = 0
                for (part in measured) {
                    if (vertical) part.place(0,start) else part.place(start,0)
                    start += if (vertical) part.height else part.width
                }
            }
        }
        if (views.size == 2) DividerGuide(drag,span,bar,vertical)
    }
}

// A cancelled Compose drag can also invoke onDragStopped. Only a real, single-pointer UP commits.
private class DividerDrag(private val vertical: Boolean) {
    private var down = 0f
    private var initial = 0f
    private var started = false
    var guide by mutableStateOf<Float?>(null)
        private set

    fun cancel() { guide = null }

    fun handle(event: MotionEvent,space: Workspace,span: Int) {
        if (event.pointerCount != 1 || event.flags and MotionEvent.FLAG_CANCELED != 0) return cancel()
        val axis = if (vertical) event.y else event.x
        if (!axis.isFinite()) return cancel()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                started = false
                initial = space.ratio
                down = axis
                guide = initial
            }
            MotionEvent.ACTION_MOVE,MotionEvent.ACTION_UP -> {
                if (guide == null) return
                if (space.ratio != initial) return cancel()
                val ratio = (initial+(axis-down)/span).coerceIn(.25f,.75f)
                if (!started && ratio != initial) {
                    started = true
                    space.visible.forEach { it.life.finishInput() }
                }
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    cancel()
                    if (ratio != initial) space.resize(ratio)
                } else guide = ratio
            }
            else -> cancel()
        }
    }
}

@Composable private fun BoxScope.DividerGuide(drag: DividerDrag,span: Int,bar: Int,vertical: Boolean) {
    val ratio = drag.guide ?: return
    val percent = (ratio*100).roundToInt()
    val shift = (span*ratio).roundToInt()+bar/2-(span+bar)/2
    Box(Modifier.matchParentSize().offset { if (vertical) IntOffset(0,shift) else IntOffset(shift,0) },
        contentAlignment=Alignment.Center) {
        val line = if (vertical) Modifier.fillMaxWidth().height(3.dp) else Modifier.fillMaxHeight().width(3.dp)
        Box(line.background(MaterialTheme.colorScheme.primary))
        val label = if (vertical) Alignment.CenterStart else Alignment.TopCenter
        Text("$percent% / ${100-percent}%",Modifier.align(label).padding(12.dp)
            .background(MaterialTheme.colorScheme.primary,RoundedCornerShape(12.dp)).padding(10.dp,6.dp),
            color=MaterialTheme.colorScheme.onPrimary,style=MaterialTheme.typography.labelLarge)
    }
}
