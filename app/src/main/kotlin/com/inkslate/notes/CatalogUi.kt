package com.inkslate.notes

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.automirrored.filled.LibraryBooks
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.inkslate.storage.*
import java.util.UUID
import kotlinx.coroutines.*

@Composable internal fun ShelfCover(covers: ShelfCovers,doc: DocumentEntity,count: Int?) {
    val images = remember(covers,doc.id) { covers.images(doc.id) }
    val bitmap by images.collectAsStateWithLifecycle(initialValue=covers.cached(doc.id))
    val blend by animateFloatAsState(if (bitmap == null) 0f else 1f,tween(140),label="首页预览")
    val shades = listOf(0xff234e59,0xff42567c,0xff7e4a43,0xff645074)
    val label = when (doc.type) {
        PDF_DOCUMENT -> "PDF"
        INFINITE_CANVAS -> "无限画布"
        else -> doc.paperSize.replace("RATIO_16_9","16:9").replace("CUSTOM","自定义")
    }
    Box(Modifier.fillMaxWidth().height(150.dp).background(Color(shades[doc.id.first().code % shades.size]))) {
        Box(Modifier.padding(start=12.dp).width(2.dp).fillMaxHeight().background(Color.White.copy(alpha=.24f)))
        if (blend < 1f) Text(doc.title,Modifier.padding(start=28.dp,top=22.dp,end=10.dp).alpha(1f-blend),
            style=MaterialTheme.typography.titleLarge,color=Color.White,maxLines=2,overflow=TextOverflow.Ellipsis)
        bitmap?.let {
            Image(it.asImageBitmap(),"首页预览 · "+doc.title,
                Modifier.fillMaxSize().padding(start=22.dp,end=10.dp,top=10.dp,bottom=10.dp),
                alpha=blend,contentScale=ContentScale.Fit)
        }
        Surface(Modifier.align(Alignment.BottomEnd).padding(6.dp),
            shape=MaterialTheme.shapes.small,color=Color(0xdb15232e)) {
            Text(if (doc.type == INFINITE_CANVAS) label else "$label · ${count ?: "…"} 页",
                Modifier.padding(horizontal=7.dp,vertical=3.dp),color=Color.White,
                style=MaterialTheme.typography.labelMedium,maxLines=1)
        }
    }
}

@Composable internal fun ShelfOrdering(settings: InkSettings) {
    var open by remember { mutableStateOf(false) }
    val options = listOf(ShelfOrder.MODIFIED to "最近修改",ShelfOrder.CREATED to "创建时间",ShelfOrder.NAME to "名称")
    val current = options.first { it.first == settings.shelfOrder }.second
    Action(Icons.Default.SwapVert,"书架排序 · $current",caption="排序") { open=true }
    if (open) AlertDialog({ open=false },title={ Text("书架排序") },
        text={
            Column {
                for ((order,label) in options) {
                    DropdownMenuItem({ Text(label) },{ settings.changeOrder(order); open=false },
                        leadingIcon={ RadioButton(order==settings.shelfOrder,null) },
                        trailingIcon={ Text(if (order==ShelfOrder.NAME) "升序" else "降序",
                            style=MaterialTheme.typography.labelMedium) })
                }
            }
        },confirmButton={ TextButton({ open=false }) { Text("取消") } })
}

private data class Destination(val id: String?,val title: String,val depth: Int)

private fun destinations(folders: List<FolderEntity>,moving: String?): List<Destination> = buildList {
    add(Destination(null,"我的书库（根目录）",0))
    val blocked = moving?.let { folders.tree(it) }.orEmpty()
    val children = folders.filter { it.trashedAt == null && it.id !in blocked }.groupBy { it.parentId }
    val stack = ArrayDeque<Destination>()
    fun enqueue(parent: String?,depth: Int) {
        for (row in children[parent].orEmpty().asReversed()) stack.add(Destination(row.id,row.title,depth))
    }
    enqueue(null,1)
    while (stack.isNotEmpty()) {
        val row = stack.removeLast()
        add(row)
        enqueue(row.id,row.depth+1)
    }
}

@Composable internal fun MoveDialog(
    title: String,folders: List<FolderEntity>,moving: String?,from: String?,busy: Boolean,
    dismiss: () -> Unit,move: (String?) -> Unit
) {
    val targets = remember(folders,moving) { destinations(folders,moving) }
    var selected by remember { mutableStateOf(from) }
    val ready = !busy && selected != from && targets.any { it.id == selected }
    AlertDialog(dismiss,title={ Text("移动「$title」",maxLines=2,overflow=TextOverflow.Ellipsis) },
        text={
            LazyColumn(Modifier.fillMaxWidth().heightIn(max=400.dp)) {
                items(targets,key={ it.id ?: "" }) { target ->
                    val current = target.id == from
                    val chosen = target.id == selected
                    Row(Modifier.fillMaxWidth().selectable(chosen,enabled=!current,role=Role.RadioButton) { selected=target.id }
                        .heightIn(min=52.dp).padding(start=(minOf(target.depth,5)*12).dp,top=6.dp,bottom=6.dp),
                        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        Icon(if (target.id==null) Icons.Default.Home else Icons.Default.Folder,null,
                            tint=if (chosen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                        Column(Modifier.weight(1f)) {
                            Text(target.title,style=MaterialTheme.typography.bodyLarge)
                            if (current) Text("当前位置",style=MaterialTheme.typography.labelMedium,
                                color=MaterialTheme.colorScheme.primary)
                        }
                        if (chosen) Icon(Icons.Default.Check,"已选",tint=MaterialTheme.colorScheme.primary)
                    }
                }
            }
        },confirmButton={ Button({ move(selected) },enabled=ready) { Text("移到这里") } },
        dismissButton={ TextButton(dismiss) { Text("取消") } })
}

internal enum class Category(val label: String) { FOLDERS("我的书库"), STARS("收藏夹"), TRASH("回收站"), TAG("标签") }

internal class CatalogFilter {
    var category by mutableStateOf(Category.FOLDERS)
    var tag by mutableStateOf<TagEntity?>(null)
    var editing by mutableStateOf<TagEntity?>(null)
    var deleting by mutableStateOf<TagEntity?>(null)
    var assigning by mutableStateOf<DocumentEntity?>(null)
    var query by mutableStateOf("")
    var open by mutableStateOf(false)
    var emptyTrash by mutableStateOf(false)
    fun choose(kind: Category,label: TagEntity?=null) {
        query = ""
        category = kind
        tag = label
        open = false
    }
}

@Composable internal fun CatalogRail(model: NotebookModel,state: CatalogFilter,modifier: Modifier=Modifier) {
    val tags by model.catalog.tags().collectAsStateWithLifecycle(emptyList())
    Column(modifier.verticalScroll(rememberScrollState()).padding(8.dp)) {
        for (kind in listOf(Category.FOLDERS,Category.STARS,Category.TRASH)) {
            val icon = when (kind) {
                Category.STARS -> Icons.Default.Star
                Category.TRASH -> Icons.Default.DeleteOutline
                else -> Icons.AutoMirrored.Filled.LibraryBooks
            }
            NavigationDrawerItem({ Text(kind.label) },state.category == kind,{ state.choose(kind) },
                icon={ Icon(icon,null) })
        }
        HorizontalDivider(Modifier.padding(vertical=10.dp))
        Row(verticalAlignment=Alignment.CenterVertically) {
            Text("标签",Modifier.weight(1f).padding(start=12.dp),style=MaterialTheme.typography.labelLarge)
            Action(Icons.Default.Add,"新建标签") { state.editing=TagEntity("","") }
        }
        for (tag in tags) Row(verticalAlignment=Alignment.CenterVertically) {
            NavigationDrawerItem({ Text(tag.title,maxLines=1,overflow=TextOverflow.Ellipsis) },
                state.tag?.id == tag.id,{ state.choose(Category.TAG,tag) },modifier=Modifier.weight(1f))
            var more by remember(tag.id) { mutableStateOf(false) }
            Box {
                Action(Icons.Default.MoreVert,"管理标签 ${tag.title}") { more=true }
                DropdownMenu(more,{ more=false }) {
                    DropdownMenuItem({ Text("重命名") },{ more=false; state.editing=tag })
                    DropdownMenuItem({ Text("删除标签") },{ more=false; state.deleting=tag })
                }
            }
        }
    }
}

@Composable internal fun CatalogDialogs(model: NotebookModel,state: CatalogFilter) {
    val dao = model.catalog
    val tags by dao.tags().collectAsStateWithLifecycle(emptyList())
    val refs by dao.assignments().collectAsStateWithLifecycle(emptyList())
    state.assigning?.let { doc ->
        AlertDialog({ state.assigning=null },title={ Text("文档标签 · "+doc.title) },
            text={ Column(Modifier.verticalScroll(rememberScrollState())) {
                for (tag in tags) {
                    val ref = DocumentTagCrossRef(doc.id,tag.id)
                    val checked = ref in refs
                    Row(Modifier.fillMaxWidth().clickable {
                        model.action { if (checked) dao.unassign(ref) else dao.assign(ref) }
                    }.padding(vertical=10.dp),verticalAlignment=Alignment.CenterVertically) {
                        Checkbox(checked,null)
                        Text(tag.title,Modifier.padding(start=12.dp))
                    }
                }
                TextButton({ state.editing=TagEntity("","") }) { Text("新建标签") }
            } },confirmButton={ TextButton({ state.assigning=null }) { Text("完成") } })
    }
    state.editing?.let { tag ->
        var title by remember(tag) { mutableStateOf(tag.title) }
        AlertDialog({ state.editing=null },title={ Text(if (tag.id.isEmpty()) "新建标签" else "重命名标签") },
            text={ OutlinedTextField(title,{ title=it.take(48) },label={ Text("标签名") },singleLine=true) },
            confirmButton={ TextButton({
                val value = title.trim()
                model.action {
                    if (tag.id.isEmpty()) dao.addTag(TagEntity(UUID.randomUUID().toString(),value))
                    else {
                        dao.renameTag(tag.id,value)
                        if (tag.id == state.tag?.id) state.tag=tag.copy(title=value)
                    }
                }
                state.editing=null
            },enabled=title.isNotBlank() && tags.none { it.id != tag.id && it.title == title.trim() }) { Text("确定") } })
    }
    state.deleting?.let { tag ->
        ConfirmDelete("删除标签「${tag.title}」？文档将保留。",{ state.deleting=null }) {
            model.action { dao.deleteTag(tag.id) }
            if (tag.id == state.tag?.id) state.choose(Category.FOLDERS)
        }
    }
    if (state.emptyTrash) ConfirmDelete("彻底清空回收站及其中所有文件？",{ state.emptyTrash=false }) {
        model.purge(null,false)
    }
}

@Composable internal fun SearchResults(model: NotebookModel,state: CatalogFilter,docs: List<DocumentEntity>) {
    val space = model.desk ?: return
    val query = state.query
    var hits by remember(query) { mutableStateOf<List<GlobalHit>?>(null) }
    var error by remember(query) { mutableStateOf(false) }
    LaunchedEffect(query,docs,model.busy) {
        if (model.busy) return@LaunchedEffect
        error=false
        delay(300)
        try {
            hits = withContext(Dispatchers.IO) { model.catalog.global(query) }
            hits = space.search(query)
        }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { error=true }
    }
    if (hits != null) space.searchWarning?.let { Text(it,color=MaterialTheme.colorScheme.error) }
    when {
        error -> Text("检索未完成，请检查文档后重试")
        hits == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
        hits.isNullOrEmpty() -> Text("没有找到匹配内容")
        else -> LazyColumn {
            items(hits.orEmpty()) { hit ->
                val doc = docs.find { it.id == hit.documentId }
                if (doc != null) ListItem(
                    overlineContent={ Text(hit.kind+(hit.pageIndex?.let { " · 第 ${it+1} 页" } ?: "")) },
                    supportingContent={ Text(hit.snippet,maxLines=2,overflow=TextOverflow.Ellipsis) },
                    modifier=Modifier.clickable { model.action { space.show(doc,hit=hit) } }) { Text(hit.title) }
            }
        }
    }
}
