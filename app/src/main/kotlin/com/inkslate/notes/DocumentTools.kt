package com.inkslate.notes

import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.inkslate.canvas.PageTemplate
import com.inkslate.canvas.contentBounds
import com.inkslate.pdf.PdfOutlineNode
import com.inkslate.pdf.forExport
import com.inkslate.storage.*
import kotlinx.coroutines.*

/** Keep the result registered when the editor disappears or the activity is recreated. */
@Composable internal fun rememberExportLauncher(model: NotebookModel): (ExportRequest) -> Unit {
    val picker = rememberSaveable { ExportPicker() }
    val receive: (Uri?) -> Unit = { uri -> picker.receive(uri, model::export) }
    val savePdf = rememberLauncherForActivityResult(CreateDocument("application/pdf"), receive)
    val savePng = rememberLauncherForActivityResult(CreateDocument("image/png"), receive)
    return launch@{ request ->
        val doc = model.book?.takeIf { it.id == request.documentId } ?: return@launch
        if (!picker.begin(request)) return@launch
        val output = request.kind
        try {
            val launcher = if (output == Output.VECTOR) savePdf else savePng
            launcher.launch(doc.title + output.suffix)
        } catch (_: Exception) {
            receive(null)
            model.message = "无法打开文件选择器"
        }
    }
}

@Composable internal fun DocumentTools(model: NotebookModel, doc: DocumentEntity,
    finishInput: () -> Unit) {
    var panel by rememberSaveable(model.paneId,doc.id) { mutableStateOf<String?>(null) }
    if (!model.infinite) Action(Icons.Default.GridView, "页面与目录", enabled = !model.busy) {
        finishInput()
        model.clearNavigationError()
        panel = "pages"
    }
    if (model.pdf != null && model.desk != null) ExcerptButton(model,finishInput)
    Action(Icons.Default.Search, "文档搜索", enabled = !model.busy) {
        finishInput()
        model.clearNavigationError()
        panel = "search"
    }
    val current = panel ?: return
    val close = { panel = null }
    // Keep the dialog open on save failure, even if a scroll had to roll back its viewport.
    val openedAt = rememberSaveable(doc.id) { model.completedJumps }
    LaunchedEffect(model.completedJumps) { if (openedAt != model.completedJumps) close() }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().safeDrawingPadding()) {
            Spacer(Modifier.matchParentSize().clickable { close() })
            Surface(Modifier.widthIn(max = 480.dp).fillMaxSize(), tonalElevation = 3.dp) {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(doc.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.titleLarge)
                        Action(Icons.Default.Close, "关闭", click = close)
                    }
                    val pdf = model.pdf
                    if (model.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    model.navigationError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                        if (!model.infinite) FilterChip(current == "pages", { panel = "pages" }, { Text("页面 · ${model.pages.size}") })
                        if (pdf != null) {
                            FilterChip(current == "outline", { panel = "outline" }, { Text("PDF 目录") })
                        }
                        FilterChip(current == "search", { panel = "search" },
                            { Text(if (pdf == null) "搜索文本框" else "搜索原文、文本框与摘录备注") })
                    }
                    if (current == "pages") Pages(model, close)
                    else SearchAndOutline(model,pdf,current)
                }
            }
        }
    }
}

@Composable private fun Pages(model: NotebookModel, close: () -> Unit) {
    var deleting by remember { mutableStateOf<Int?>(null) }
    val document = model.document ?: return
    val rows = document.pages
    var marginId by rememberSaveable(model.paneId) { mutableStateOf<String?>(null) }
    marginId?.let { id ->
        rows.find { it.id == id }?.let { MarginDialog(model,it,{ marginId=null },close) }
    }
    val notes = document.annotations
    var filter by rememberSaveable(model.paneId) { mutableStateOf(PageFilter.ALL) }
    LaunchedEffect(notes) { notes.start() }
    Row(Modifier.horizontalScroll(rememberScrollState()),Arrangement.spacedBy(8.dp)) {
        PageFilter.entries.forEach { choice ->
            FilterChip(filter == choice,{ filter=choice },{ Text(choice.label) })
        }
    }
    if (filter == PageFilter.ANNOTATED && !notes.ready) {
        AnnotationStatus(notes)
        return
    }
    val visible by remember(document,filter) { derivedStateOf { document.filtered(filter) } }
    if (visible.isEmpty()) {
        Text(if (filter == PageFilter.BOOKMARKED) "暂无书签，点按页码旁的书签图标即可添加" else "这本文档还没有批注",
            Modifier.fillMaxWidth().padding(vertical=24.dp),color=MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    val grid = key(filter) { rememberLazyGridState(visible.indexOf(model.index).coerceAtLeast(0)) }
    LazyVerticalGrid(GridCells.Adaptive(132.dp), state = grid,
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // Always use the full logical ordinal for management, even on a sparse result.
        items(visible, key = { rows[it].id }) { i ->
            val page = rows[i]
            var menu by remember { mutableStateOf(false) }
            var insertion by remember { mutableStateOf<Int?>(null) }
            var failed by remember { mutableStateOf(false) }
            val bitmap by produceState<Bitmap?>(null, page) {
                delay(75) // Items that scrolled away never enter the renderer queue.
                try { value = model.thumbnailFor(page) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { failed = true }
                catch (_: OutOfMemoryError) { failed = true }
            }
            Card(onClick = { model.jump(page) },
                colors = CardDefaults.cardColors(containerColor = if (model.index == i)
                    MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer)) {
                Box(Modifier.fillMaxWidth().height(152.dp).padding(8.dp), contentAlignment = Alignment.Center) {
                    bitmap?.let { Image(it.asImageBitmap(), "第 ${i+1} 页", Modifier.fillMaxSize()) }
                        ?: Text(if (failed) "预览不可用" else "…")
                }
                Row(Modifier.padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (page.bookmarked) Icon(Icons.Default.Bookmark,"已加书签",
                        Modifier.size(16.dp),tint=MaterialTheme.colorScheme.primary)
                    val tag = page.sourcePdfPageIndex?.let { "PDF ${it+1}" } ?: "笔记"
                    Text("${i+1} · $tag", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
                    Box {
                        Action(Icons.Default.MoreVert, "管理第 ${i+1} 页", enabled = !model.busy) { menu = true }
                        DropdownMenu(menu, { menu = false; insertion = null }) {
                            val at = insertion
                            if (at == null) {
                                DropdownMenuItem({ Text("页面留白") },{
                                    menu = false
                                    marginId = page.id
                                },enabled=!model.busy)
                                DropdownMenuItem({ Text("在此页前插入") }, { insertion = i })
                                DropdownMenuItem({ Text("在此页后插入") }, { insertion = i+1 })
                                DropdownMenuItem({ Text("上移") }, { model.movePage(i, i-1); close() }, enabled = i > 0)
                                DropdownMenuItem({ Text("下移") }, { model.movePage(i, i+1); close() }, enabled = i < rows.lastIndex)
                                DropdownMenuItem({ Text("删除") }, { menu = false; deleting = i }, enabled = rows.size > 1)
                            } else {
                                if (model.book?.defaultBackgroundAsset != null) {
                                    DropdownMenuItem({ Text("沿用默认底图") }, {
                                        model.insertPage(at,PageTemplate.BLANK,i,inherit=true)
                                        close()
                                    })
                                }
                                PageTemplate.entries.forEach { template ->
                                    DropdownMenuItem({ Text(templateLabels[template.ordinal]) }, {
                                        model.insertPage(at, template, i)
                                        close()
                                    })
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    deleting?.let { i ->
        ConfirmDelete("删除第 ${i+1} 页？", { deleting = null }) { model.deletePage(i); close() }
    }
}

private fun flatten(nodes: List<PdfOutlineNode>, depth: Int = 0): List<Pair<Int, PdfOutlineNode>> =
    buildList {
        for (node in nodes) {
            add(depth to node)
            addAll(flatten(node.children, depth + 1))
        }
    }

@Composable private fun SearchAndOutline(model: NotebookModel, pdf: PdfSession?, panel: String) {
    val rows = model.pages
    val plan = remember(rows) { rows.plan() }
    var hint by remember(panel) { mutableStateOf("") }
    fun jump(source: Int?) {
        val i = source?.let(plan::logicalIndex)
        if (i != null) model.jump(rows[i])
        else hint = if (source == null) "此书签没有页码" else "原 PDF 第 ${source+1} 页已移除"
    }
    if (hint.isNotEmpty()) Text(hint, color = MaterialTheme.colorScheme.error)
    if (panel == "outline" && pdf != null) {
        val tree = pdf.outline
        when {
            pdf.outlineError -> Text("目录读取失败")
            tree == null -> Text("正在读取目录…")
            tree.isEmpty() -> Text("此 PDF 没有目录书签")
            else -> {
                val nodes = remember(tree) { flatten(tree) }
                LazyColumn {
                    items(nodes) { (depth, item) ->
                        ListItem(modifier = Modifier
                            .padding(start = (depth.coerceAtMost(5)*14).dp)
                            .clickable { jump(item.sourcePdfPageIndex) },
                            trailingContent = { Text(item.sourcePdfPageIndex?.let(plan::logicalIndex)
                                ?.let { "第 ${it+1} 页" } ?: "—") }) { Text(item.title) }
                    }
                }
            }
        }
        return
    }
    var query by rememberSaveable { mutableStateOf("") }
    OutlinedTextField(query, { query = it.take(128) }, Modifier.fillMaxWidth(), singleLine = true,
        label = { Text("在此文档中查找") })
    if (pdf != null) Row(verticalAlignment = Alignment.CenterVertically) {
        Text(pdf.status, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        if (pdf.indexingNow) TextButton(onClick = pdf::pause) { Text("暂停") }
        else if (pdf.status != "索引已完成") TextButton(onClick = pdf::resume) { Text("继续索引") }
    }
    if (query.isBlank()) return
    var hits by remember(query,model.revision) { mutableStateOf<List<SearchHit>?>(null) }
    LaunchedEffect(pdf, query, pdf?.indexingNow, model.revision) {
        hint = ""
        delay(180)
        try {
            // Search while extraction is still progressing, even with many pages per second.
            do {
                val active = pdf?.indexingNow == true
                hits = model.search(query)
                if (active) delay(500)
            } while (active)
        }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { hint = "检索失败，请检查页面保存状态后重试" }
    }
    val matches = hits
    val ordinals = remember(rows) { rows.withIndex().associate { it.value.id to it.index } }
    if (matches == null) {
        if (hint.isEmpty()) Text("查找中…")
    } else if (matches.isEmpty()) Text(if (pdf == null) "没有匹配的文本框" else "已索引页面中未找到文字，扫描件可能没有文本层")
    else LazyColumn {
        items(matches, key = { "${it.pageId}/${it.sourcePdfPageIndex}/${it.excerptId}" }) { hit ->
            val i = ordinals[hit.pageId] ?: return@items
            val page = if (model.infinite) "无限画布" else "第 ${i+1} 页"
            ListItem(supportingContent = { Text(hit.snippet, maxLines = 4, overflow = TextOverflow.Ellipsis) },
                modifier = Modifier.clickable { model.jump(hit) }) {
                Text(when {
                    hit.excerptId != null -> "摘录备注 · $page"
                    hit.textIndex == null -> "$page · PDF 原文"
                    else -> "$page · 文本框"
                })
            }
        }
    }
}

private enum class MenuPage(val label: String) {
    MAIN("更多"), TEMPLATE("纸张模板"), EXPORT("导出"), SETTINGS("设置")
}

@Composable internal fun MoreTools(model: NotebookModel,doc: DocumentEntity,launch: (ExportRequest) -> Unit,
                                   finishInput: () -> Unit) {
    var menu by rememberSaveable(model.paneId,doc.id) { mutableStateOf<MenuPage?>(null) }
    var choosingPaper by rememberSaveable(doc.id) { mutableStateOf<String?>(null) }
    var removing by remember(doc.id) { mutableStateOf<Int?>(null) }
    var margins by rememberSaveable(model.paneId,doc.id) { mutableStateOf<String?>(null) }
    margins?.let { id ->
        model.pages.find { it.id == id }?.let { MarginDialog(model,it,{ margins=null },{ margins=null }) }
    }
    val index = model.index
    val total = model.pages.size
    val paper = model.pages.getOrNull(index)
    val canChangePaper = !model.busy && paper != null && paper.sourcePdfPageIndex == null
    val backup = LocalBackup.current
    Action(Icons.Default.MoreHoriz,"更多") { finishInput(); menu = MenuPage.MAIN }
    removing?.let { page ->
        if (!model.busy && total > 1 && page == index) ConfirmDelete("删除第 ${page+1} 页？",
            { removing=null }) { removing=null; model.deletePage(page) }
    }
    val page = menu ?: return
    if (page == MenuPage.SETTINGS) {
        SettingsDialog(model.settings) { menu = null }
        return
    }
    fun close() { menu = null; choosingPaper = null }
    if (page == MenuPage.TEMPLATE && choosingPaper != null) {
        if (paper == null || choosingPaper != paper.id || paper.sourcePdfPageIndex != null || model.infinite) {
            LaunchedEffect(Unit) { close() }
            return
        }
        PaperPicker(model,paper.width,paper.height,false,null,paper.backgroundMode,{ choosingPaper=null }) { name,mode,scope ->
            close()
            model.customPaper(paper.id,name,mode,scope)
        }
        return
    }
    fun back() { menu = if (page == MenuPage.MAIN) null else MenuPage.MAIN }
    if (page == MenuPage.EXPORT && !model.infinite) {
        ExportOptions(model,::close,::back) { request -> close(); launch(request) }
        return
    }
    Dialog(onDismissRequest=::back,properties=DialogProperties(usePlatformDefaultWidth=false)) {
        Box(Modifier.fillMaxSize().safeDrawingPadding()) {
            Spacer(Modifier.matchParentSize().clickable { close() })
            Surface(Modifier.align(Alignment.TopEnd).padding(12.dp).widthIn(max=300.dp).fillMaxWidth(),
                shape=MaterialTheme.shapes.large,tonalElevation=6.dp) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical=6.dp)) {
                    Row(Modifier.fillMaxWidth().padding(start=16.dp),verticalAlignment=Alignment.CenterVertically) {
                        Text(page.label,Modifier.weight(1f),style=MaterialTheme.typography.titleMedium)
                        Action(Icons.Default.Close,"关闭菜单",click=::close)
                    }
                    HorizontalDivider()
                    when (page) {
                        MenuPage.MAIN -> {
                            val tapes = model.active?.scene?.tapes.orEmpty()
                            if (tapes.isNotEmpty()) DropdownMenuItem({
                                Text(if (tapes.any { !it.revealed }) "全部掀开" else "全部盖回")
                            },{ close(); model.edit { toggleAllTapes() } },enabled=!model.busy,
                                leadingIcon={ Icon(Icons.Default.Layers,null) })
                            if (!model.infinite) {
                                DropdownMenuItem({Text("加页")},{ close(); model.addPage() },enabled=!model.busy)
                                DropdownMenuItem({Text("删页")},{ close(); removing=index },enabled=!model.busy && total>1)
                                DropdownMenuItem({Text(if (model.continuous) "切换横向翻页" else "切换纵向连续滚动")},
                                    { close(); model.toggleLayout() },enabled=!model.busy)
                            }
                            if (!model.infinite) DropdownMenuItem({ Text("页面留白") },{
                                close()
                                margins = paper?.id
                            },enabled=!model.busy && paper != null,leadingIcon={ Icon(Icons.Default.AspectRatio,null) })
                            if (model.pdf != null) {
                                val shown = model.settings.showExcerptFrames
                                DropdownMenuItem({ Text("显示原文摘录框") },{
                                    model.settings.changeExcerptFrames(!shown)
                                    close()
                                },trailingIcon={ Switch(shown,null) })
                            }
                            model.desk?.let { space ->
                                DropdownMenuItem({ Text(space.orientation.action) },{ close(); space.switchOrientation() },
                                    enabled=!model.busy && !space.locked,leadingIcon={
                                        Icon(if (space.orientation==SplitOrientation.VERTICAL)
                                            Icons.Default.VerticalSplit else Icons.Default.HorizontalSplit,null)
                                    })
                            }
                            DropdownMenuItem({Text("纸张模板")},{ menu=MenuPage.TEMPLATE },enabled=canChangePaper,
                                trailingIcon={Icon(Icons.Default.ChevronRight,null)})
                            DropdownMenuItem({Text("切换护眼模式")},{ model.dark=!model.dark; close() },
                                trailingIcon={ if (model.dark) Icon(Icons.Default.Check,null) })
                            Box(Modifier.padding(horizontal=16.dp)) { PdfNightOptions(model.settings) }
                            HorizontalDivider()
                            DropdownMenuItem({Text("导出")},{ menu=MenuPage.EXPORT },enabled=!model.busy,
                                trailingIcon={Icon(Icons.Default.ChevronRight,null)})
                            if (backup != null) DropdownMenuItem({Text("导出单本备份（.zip）")},
                                { close(); backup.save(doc) },enabled=!model.busy)
                            DropdownMenuItem({Text("设置")},{ menu=MenuPage.SETTINGS })
                        }
                        MenuPage.TEMPLATE -> {
                            var inherit by remember { mutableStateOf(false) }
                            if (!model.infinite) {
                                DropdownMenuItem({ Text("自定义底图") },{ choosingPaper=paper?.id },enabled=canChangePaper,
                                    leadingIcon={ Icon(Icons.Default.Image,null) },
                                    trailingIcon={ if (paper?.backgroundAssetName != null) Icon(Icons.Default.Check,null)
                                        else Icon(Icons.Default.ChevronRight,null) })
                                HorizontalDivider()
                                DropdownMenuItem({ Text("内置模板也设为新页默认") },{ inherit=!inherit },
                                    leadingIcon={ Checkbox(inherit,null) },enabled=canChangePaper)
                            }
                            PageTemplate.entries.filterNot { model.infinite && it == PageTemplate.CORNELL }.forEach { template ->
                                DropdownMenuItem({Text(templateLabels[template.ordinal])},{
                                    close()
                                    model.template(template,if (inherit) PaperScope.PAGE_AND_DEFAULT else PaperScope.PAGE)
                                },enabled=canChangePaper,trailingIcon={
                                    if (paper?.template == template.name && paper.backgroundAssetName == null)
                                        Icon(Icons.Default.Check,null)
                                })
                            }
                        }
                        MenuPage.EXPORT -> {
                            // Paged documents use ExportOptions. The board keeps its content bounds.
                            var keepTape by rememberSaveable(model.paneId,doc.id) { mutableStateOf(false) }
                            TapeOption(keepTape) { keepTape=it }
                            listOf(Output.VECTOR,Output.PAGE).forEach { output ->
                                val label = if (output == Output.VECTOR) "按内容导出 PDF" else "按内容导出 PNG"
                                DropdownMenuItem({Text(label)},{
                                    close()
                                    if (model.active?.scene?.forExport(keepTape)?.contentBounds() == null)
                                        model.message = "画布为空，请先添加内容"
                                    else if (paper != null) launch(ExportRequest(output,doc.id,paper.id,keepTape))
                                },enabled=!model.busy && paper != null)
                            }
                        }
                        MenuPage.SETTINGS -> Unit
                    }
                    if (page != MenuPage.MAIN) TextButton(onClick=::back) { Text("返回更多") }
                }
            }
        }
    }
}
