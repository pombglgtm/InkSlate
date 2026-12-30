package com.inkslate.notes

import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfoV2
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.inkslate.canvas.BackgroundMode
import com.inkslate.canvas.PageTemplate
import com.inkslate.canvas.PaperSize

class MainActivity : ComponentActivity() {
    private val model by viewModels<NotebookModel>()
    private val space by lazy { model.desk ?: Workspace(model) }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        receive(intent,savedInstanceState!=null)
        enableEdgeToEdge()
        setContent {
            val dark = model.dark
            val colors = if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
            val full = space.current?.immersive ?: model.immersive
            LaunchedEffect(full,dark) { applyBars(full,dark) }
            MaterialTheme(colorScheme=colors) {
                Surface(Modifier.fillMaxSize().onPreviewKeyEvent {
                    space.current?.shortcut(it.nativeKeyEvent,currentFocus?.onCheckIsTextEditor()==true) == true
                }) {
                    Box(if (full) Modifier.fillMaxSize() else Modifier.fillMaxSize().safeDrawingPadding()) {
                        WorkspaceUi(space)
                    }
                }
            }
        }
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        receive(intent,restored=false)
    }

    private fun receive(request: Intent,restored: Boolean) {
        if (request.action != Intent.ACTION_VIEW && request.action != Intent.ACTION_SEND) return
        // The ViewModel owns any in-flight copy. Never leave an external payload
        // as the launch intent of a recreated activity, even after a rejection.
        setIntent(Intent(this,MainActivity::class.java).setAction(Intent.ACTION_MAIN))
        if (restored || request.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val uri = try { request.sharedPdf() } catch (_: RuntimeException) { null }
        if (uri == null) model.message = "未收到可打开的 PDF，请重新选择文件"
        else space.home.importPdf(uri,external=true)
    }

    override fun onKeyDown(keyCode: Int,event: android.view.KeyEvent): Boolean {
        if (space.current?.shortcut(event,currentFocus?.onCheckIsTextEditor() == true) == true) return true
        return super.onKeyDown(keyCode,event)
    }
    internal fun applyBars(full: Boolean,dark: Boolean) {
        val bars = WindowCompat.getInsetsController(window,window.decorView)
        bars.isAppearanceLightStatusBars = !dark
        bars.isAppearanceLightNavigationBars = !dark
        bars.systemBarsBehavior = if (full) WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            else WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
        if (full) bars.hide(WindowInsetsCompat.Type.systemBars()) else bars.show(WindowInsetsCompat.Type.systemBars())
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && (space.current?.immersive ?: model.immersive)) applyBars(true,model.dark)
    }
    override fun onStop() {
        try {
            space.stop()
        } finally {
            super.onStop()
        }
    }
}

internal val templateLabels = listOf("空白","横线","点阵","方格","康奈尔")
private val paperLabels = listOf("A4","B5","16:9","自定义")

@Composable internal fun Action(icon: ImageVector,label: String,selected: Boolean = false,
    enabled: Boolean = true,caption: String? = null,click: () -> Unit) {
    IconButton(onClick=click,enabled=enabled,colors=IconButtonDefaults.iconButtonColors(
        containerColor=if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
        contentColor=if (selected) MaterialTheme.colorScheme.onPrimaryContainer else LocalContentColor.current
    )) {
        if (caption == null) Icon(icon,label,Modifier.size(22.dp))
        else Column(horizontalAlignment=Alignment.CenterHorizontally) {
            Icon(icon,label,Modifier.size(19.dp))
            Text(caption,fontSize=10.sp,lineHeight=12.sp,maxLines=1)
        }
    }
}

private data class Item(val id: String,val title: String,val folder: Boolean) : java.io.Serializable

@Composable internal fun Shelf(model: NotebookModel) {
    val folders by model.folders.collectAsStateWithLifecycle(emptyList())
    val docs by model.notebooks.collectAsStateWithLifecycle(emptyList())
    val state = remember { CatalogFilter() }
    val trashed by model.catalog.trash().collectAsStateWithLifecycle(emptyList())
    val trashFolders by model.catalog.trashFolders().collectAsStateWithLifecycle(emptyList())
    val assignments by model.catalog.assignments().collectAsStateWithLifecycle(emptyList())
    val trash = state.category == Category.TRASH
    val normal = state.category == Category.FOLDERS
    val backup = LocalBackup.current
    val pageCounts by model.counts.collectAsStateWithLifecycle(emptyList())
    val counts = remember(pageCounts) { pageCounts.associate { it.documentId to it.total } }
    val picker = rememberLauncherForActivityResult(OpenDocument()) { uri -> uri?.let { model.importPdf(it) } }
    val current = folders.find { normal && it.id == model.folder }
    val labels = assignments.filter { it.tagId == state.tag?.id }.map { it.documentId }.toSet()
    val books = when (state.category) {
        Category.FOLDERS -> docs.filter { it.folderId == model.folder }
        Category.TRASH -> trashed
        Category.STARS -> docs.filter { it.favorite }
        Category.TAG -> docs.filter { it.id in labels }
    }
    val dirs = when {
        normal -> folders.filter { it.parentId == model.folder }
        trash -> trashFolders
        else -> emptyList()
    }
    val booksById = remember(books) { books.associateBy { it.id } }
    val children = dirs.map { Item(it.id,it.title,true) } + books.map { Item(it.id,it.title,false) }
    val window = currentWindowAdaptiveInfoV2().windowSizeClass
    val wide = window.isWidthAtLeastBreakpoint(840)
    val compact = !window.isWidthAtLeastBreakpoint(600)
    var edit by rememberSaveable { mutableStateOf<Item?>(null) }
    var remove by remember { mutableStateOf<Item?>(null) }
    var moving by remember { mutableStateOf<Pair<Item,String?>?>(null) }
    moving?.let { (item,from) ->
        MoveDialog(item.title,folders,item.id.takeIf { item.folder },from,model.busy,{ moving=null }) { target ->
            moving = null
            model.move(item.id,item.folder,from,target)
        }
    }
    BackHandler(current != null) { model.folder = current?.parentId }
    CatalogDialogs(model,state)
    if (state.open && !wide) androidx.compose.ui.window.Dialog({ state.open=false }) {
        Surface(shape=MaterialTheme.shapes.large) { CatalogRail(model,state,Modifier.width(260.dp)) }
    }
    Row(Modifier.fillMaxSize()) {
        if (wide) CatalogRail(model,state,Modifier.width(204.dp).fillMaxHeight())
        Column(Modifier.weight(1f).fillMaxHeight().padding(horizontal=16.dp)) {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                if (!wide) Action(Icons.Default.Menu,"书库导航") { state.open=true }
                else Icon(Icons.Default.AutoStories,null,tint=MaterialTheme.colorScheme.primary)
                Text("InkSlate",Modifier.weight(1f).padding(start=8.dp),style=MaterialTheme.typography.titleLarge,
                    fontWeight=FontWeight.Bold,maxLines=1,overflow=TextOverflow.Ellipsis)
                Action(Icons.Default.PictureAsPdf,"导入 PDF",enabled=!model.busy,caption="导入") {
                    picker.launch(arrayOf("application/pdf"))
                }
                Action(if (model.dark) Icons.Default.LightMode else Icons.Default.DarkMode,"切换护眼模式") { model.dark = !model.dark }
                SettingsAction(model.settings)
            }
            model.desk?.takeIf { it.order.isNotEmpty() }?.let { TabBar(it,Modifier.fillMaxWidth()) }
            OutlinedTextField(state.query,{ state.query=it.take(128) },modifier=Modifier.fillMaxWidth(),singleLine=true,
                placeholder={ Text(if (compact) "搜索标题、标签、正文" else "全库搜索 · 标题、标签、文本框、PDF 原文",maxLines=1,overflow=TextOverflow.Ellipsis) },
                leadingIcon={ Icon(Icons.Default.Search,null) },
                trailingIcon={ if (state.query.isNotEmpty()) Action(Icons.Default.Close,"清空搜索") { state.query="" } })
            Spacer(Modifier.height(14.dp))
            if (state.query.isNotBlank()) SearchResults(model,state,docs)
            else {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    if (current != null) Action(Icons.AutoMirrored.Filled.ArrowBack,"上一级") { model.folder=current.parentId }
                    Text(current?.title ?: state.tag?.title ?: state.category.label,Modifier.weight(1f),
                        style=if (compact) MaterialTheme.typography.titleMedium else MaterialTheme.typography.headlineSmall,
                        maxLines=1,overflow=TextOverflow.Ellipsis)
                    if (!trash) ShelfOrdering(model.settings)
                    if (trash) TextButton({ state.emptyTrash=true },enabled=children.isNotEmpty()) { Text("清空回收站") }
                    if (normal) {
                        Action(Icons.Default.CreateNewFolder,"新建文件夹") { edit=Item("","",true) }
                        Button(onClick={edit=Item("","",false)},
                            contentPadding=if (compact) PaddingValues(horizontal=14.dp) else ButtonDefaults.ContentPadding) {
                            if (!compact || current == null) Icon(Icons.Default.Add,null)
                            Text("新笔记",maxLines=1)
                        }
                    }
                }
                Spacer(Modifier.height(18.dp))
                if (children.isEmpty()) Column(Modifier.fillMaxSize(),Arrangement.Center,Alignment.CenterHorizontally) {
                    if (!normal) Text(if (trash) "回收站为空" else "暂无文档")
                    else {
                        Icon(Icons.Default.EditNote,null,Modifier.size(76.dp),tint=MaterialTheme.colorScheme.primary)
                        Text("从第一本笔记开始",style=MaterialTheme.typography.titleLarge)
                        OutlinedButton(onClick={edit=Item("","",false)}) { Text("新建笔记本") }
                    }
                }
                LazyVerticalGrid(GridCells.Adaptive(if (wide) 216.dp else 148.dp),
                    horizontalArrangement=Arrangement.spacedBy(16.dp),verticalArrangement=Arrangement.spacedBy(18.dp),
                    contentPadding=PaddingValues(bottom=28.dp)) {
                    items(children,key={it.id}) { item ->
                        var menu by remember { mutableStateOf(false) }
                        val doc = booksById[item.id]
                        ElevatedCard(onClick={ if (trash) menu=true else if (item.folder) model.folder=item.id else doc?.let(model::open) },
                            shape=RoundedCornerShape(16.dp)) {
                            if (doc != null) ShelfCover(model.host.covers,doc,counts[doc.id])
                            Row(Modifier.fillMaxWidth().padding(start=12.dp),verticalAlignment=Alignment.CenterVertically) {
                                if (item.folder) Icon(Icons.Default.Folder,null,Modifier.padding(end=8.dp),tint=MaterialTheme.colorScheme.primary)
                                Text(item.title,Modifier.weight(1f).padding(end=4.dp),
                                    maxLines=2,overflow=TextOverflow.Ellipsis)
                                if (!trash && doc != null) Action(if (doc.favorite) Icons.Default.Star else Icons.Default.StarBorder,
                                    if (doc.favorite) "取消收藏" else "加入收藏夹",doc.favorite) {
                                    model.action { model.catalog.favorite(doc.id,!doc.favorite) }
                                }
                                Box {
                                    Action(Icons.Default.MoreVert,"管理 ${item.title}") { menu=true }
                                    DropdownMenu(menu,{menu=false}) {
                                        if (trash) {
                                            DropdownMenuItem({Text("恢复")},{
                                                menu=false
                                                model.action { model.catalog.restoreItem(item.id,item.folder) }
                                            })
                                            DropdownMenuItem({Text("彻底删除")},{ menu=false; remove=item })
                                        } else {
                                            if (doc != null) {
                                                DropdownMenuItem({Text("管理标签")},{ menu=false; state.assigning=doc })
                                                if (backup != null) DropdownMenuItem({Text("导出单本备份（.zip）")},{ menu=false; backup.save(doc) })
                                            }
                                            DropdownMenuItem({Text("移动到…")},{
                                                menu = false
                                                moving = item to if (item.folder) model.folder else doc?.folderId
                                            },
                                                enabled=!model.busy,leadingIcon={ Icon(Icons.AutoMirrored.Filled.DriveFileMove,null) })
                                            DropdownMenuItem({Text("重命名")},{menu=false;edit=item})
                                            DropdownMenuItem({Text("移入回收站")},{menu=false;remove=item})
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
    edit?.let { item ->
        val create = item.id.isEmpty()
        var title by rememberSaveable { mutableStateOf(item.title) }
        var paper by rememberSaveable { mutableStateOf(PaperSize.A4) }
        var template by rememberSaveable { mutableStateOf(PageTemplate.BLANK) }
        var width by rememberSaveable { mutableStateOf("900") }
        var height by rememberSaveable { mutableStateOf("1200") }
        var infinite by rememberSaveable { mutableStateOf(false) }
        var picking by rememberSaveable { mutableStateOf(false) }
        var background by rememberSaveable { mutableStateOf<String?>(null) }
        var mode by rememberSaveable { mutableStateOf(BackgroundMode.FILL) }
        var inherit by rememberSaveable { mutableStateOf(true) }
        val custom = !infinite && paper == PaperSize.CUSTOM
        val w = if (custom) width.toIntOrNull() ?: 0 else paper.width
        val h = if (custom) height.toIntOrNull() ?: 0 else paper.height
        if (picking) PaperPicker(model,w.coerceIn(200,4096).toFloat(),h.coerceIn(200,4096).toFloat(),
            true,background,mode,{ picking=false },{ name -> if (name == background) background=null }) { name,layout,_ ->
            background = name
            mode = layout
            picking = false
        } else AlertDialog(onDismissRequest={edit=null},title={Text(if (!create) "重命名" else if (item.folder) "新建文件夹" else "新建笔记本")},
            text={
                Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(title,{title=it.take(80)},label={Text("名称")},singleLine=true)
                    if (create && !item.folder) {
                        Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                            FilterChip(!infinite,{infinite=false},{Text("分页笔记本")})
                            FilterChip(infinite,{
                                infinite=true
                                background=null
                                if (template==PageTemplate.CORNELL) template=PageTemplate.DOTTED
                            },{Text("无限画布")})
                        }
                        if (infinite) Text("向任意方向书写，导出时自动适配内容。",style=MaterialTheme.typography.bodySmall)
                        else Text("纸张")
                        if (!infinite) Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                            PaperSize.entries.forEach {
                                FilterChip(paper==it,{paper=it},{Text(paperLabels[it.ordinal])})
                            }
                        }
                        if (custom) Row(horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                            OutlinedTextField(width,{width=it.filter(Char::isDigit).take(4)},Modifier.weight(1f),label={Text("宽 200–4096")})
                            OutlinedTextField(height,{height=it.filter(Char::isDigit).take(4)},Modifier.weight(1f),label={Text("高 200–4096")})
                        }
                        Text("模板")
                        Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                            PageTemplate.entries.filterNot { infinite && it==PageTemplate.CORNELL }.forEach {
                                FilterChip(background == null && template==it,{template=it; background=null},{Text(templateLabels[it.ordinal])})
                            }
                        }
                        if (!infinite) {
                            OutlinedButton({ picking=true },enabled=!model.busy) {
                                Icon(Icons.Default.Image,null)
                                Spacer(Modifier.width(8.dp))
                                Text("自定义底图")
                            }
                            if (background != null) {
                                Text("已选底图 · ${mode.label}",style=MaterialTheme.typography.bodyMedium)
                                Row(Modifier.fillMaxWidth().clickable { inherit = !inherit },
                                    verticalAlignment=Alignment.CenterVertically) {
                                    Checkbox(inherit,null)
                                    Spacer(Modifier.width(8.dp))
                                    Text("新页沿用此底图")
                                }
                            }
                        }
                    }
                }
            },confirmButton={
                TextButton(enabled=!model.busy && title.isNotBlank() && w in 200..4096 && h in 200..4096,onClick={
                    when {
                        !create -> model.rename(item.id,title.trim(),item.folder)
                        item.folder -> model.newFolder(title.trim())
                        else -> model.create(title.trim(),paper,w.toFloat(),h.toFloat(),template,infinite,background,mode,inherit)
                    }
                    edit=null
                }) {Text("确定")}
            },dismissButton={TextButton(onClick={edit=null}) {Text("取消")}})
    }
    remove?.let { item ->
        if (trash) ConfirmDelete("彻底删除「${item.title}」${if(item.folder) "和全部子内容" else ""}？",{remove=null}) {
            model.purge(item.id,item.folder)
        } else AlertDialog({ remove=null },title={ Text("将「${item.title}」移入回收站？") },
            text={ Text(if (item.folder) "将一起移入所有子文件夹和文档。" else "之后可从回收站恢复。") },
            confirmButton={ TextButton({ model.remove(item.id,item.folder); remove=null }) { Text("移入回收站") } },
            dismissButton={ TextButton({ remove=null }) { Text("取消") } })
    }
}

@Composable internal fun ConfirmDelete(title: String,close: ()->Unit,confirm: ()->Unit) {
    AlertDialog(onDismissRequest=close,title={Text(title)},text={Text("此操作无法撤销。")},
        confirmButton={TextButton(onClick={confirm();close()}) {Text("删除",color=MaterialTheme.colorScheme.error)}},
        dismissButton={TextButton(onClick=close) {Text("取消")}})
}
