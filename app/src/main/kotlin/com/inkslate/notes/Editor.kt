package com.inkslate.notes

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.inkslate.canvas.*
import com.inkslate.storage.DocumentEntity

private enum class Dock(val label: String) { TOP("上边"),BOTTOM("下边"),LEFT("左边"),RIGHT("右边") }

@Composable internal fun Editor(model: NotebookModel,doc: DocumentEntity,lifecycle: EditorLifecycle,
    export: (Output) -> Unit) {
    var dock by rememberSaveable { mutableStateOf(Dock.TOP) }
    var removing by remember { mutableStateOf(false) }
    var showTemplate by remember { mutableStateOf(false) }
    val rev = model.revision
    val dark = model.dark
    val pane = model.active
    val full = model.immersive
    val index = model.index
    val total = model.pages.size
    fun leave() { lifecycle.finishInput(); model.desk?.shelf() ?: model.leave() }
    fun fullscreen(value: Boolean) {
        lifecycle.finishInput()
        model.desk?.fullscreen(value) ?: run { model.immersive = value }
        model.refresh()
    }
    BackHandler { if (full) fullscreen(false) else leave() }
    val toolbox = @Composable {
        if (!full) {
            if (pane != null) Toolbox(model,pane,rev,dock) { dock=it }
            else if (dock == Dock.LEFT || dock == Dock.RIGHT) Spacer(Modifier.width(48.dp))
            else Spacer(Modifier.height(48.dp))
        }
    }
    Column(Modifier.fillMaxSize()) {
        if (!full) {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                Action(Icons.AutoMirrored.Filled.ArrowBack,"返回书库") { leave() }
                val desk = model.desk
                if (desk != null) {
                    TabBar(desk,Modifier.weight(2f))
                    Action(Icons.Default.Add,"打开其他文档") { leave() }
                    Action(Icons.Default.VerticalSplit,"左右分屏",desk.paired,caption="双开") { desk.toggle() }
                } else Text(doc.title,Modifier.weight(1f).padding(horizontal=4.dp),
                    style=MaterialTheme.typography.titleMedium,maxLines=1,overflow=TextOverflow.Ellipsis)
                Row(Modifier.weight(4f).horizontalScroll(rememberScrollState()),
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.End) {
                    DocumentTools(model,doc,export,lifecycle::finishInput)
                    if (model.pdf != null) Action(Icons.Default.Crop,"摘录框选",model.rich?.capturing==true,
                        enabled=!model.busy,caption="摘录") {
                        lifecycle.finishInput()
                        model.rich?.let { it.zoom.reset(); it.capturing = !it.capturing; it.placingText = false }
                        model.refresh()
                    }
                    InsertTools(model,lifecycle::finishInput)
                    Action(Icons.Default.CenterFocusStrong,"局部放大书写",selected=model.rich?.zoom?.enabled==true,
                        enabled=!model.busy && pane!=null,caption="放大窗") {
                        lifecycle.finishInput()
                        model.toggleZoom()
                    }
                    if (model.infinite) {
                        Action(Icons.Default.MyLocation,"回原点",enabled=!model.busy,caption="原点") {
                            lifecycle.finishInput()
                            model.boardView(BoardView.HOME)
                        }
                        Action(Icons.Default.FitScreen,"适配内容",enabled=!model.busy,caption="适配") {
                            lifecycle.finishInput()
                            model.boardView(BoardView.CONTENT)
                        }
                    } else {
                        Action(Icons.Default.ChevronLeft,"上一页",enabled=index>0) { lifecycle.finishInput(); model.jump(index-1) }
                        Text("${index+1} / $total",style=MaterialTheme.typography.labelLarge)
                        Action(Icons.Default.ChevronRight,"下一页",enabled=index+1<total) { lifecycle.finishInput(); model.jump(index+1) }
                        Action(Icons.AutoMirrored.Filled.NoteAdd,"加页",enabled=!model.busy) { lifecycle.finishInput(); model.addPage() }
                        Action(Icons.Default.DeleteOutline,"删页",enabled=!model.busy && total>1) { removing=true }
                        Action(if (model.continuous) Icons.Default.SwapVert else Icons.Default.SwapHoriz,
                            if (model.continuous) "切换横向翻页" else "切换纵向连续滚动",
                            caption=if (model.continuous) "纵滚" else "横翻") { lifecycle.finishInput(); model.toggleLayout() }
                    }
                    Box {
                        Action(Icons.Default.GridOn,"纸张模板",
                            enabled=!model.busy && model.pages.getOrNull(index)?.sourcePdfPageIndex == null) { showTemplate=true }
                        DropdownMenu(showTemplate,{showTemplate=false}) {
                            PageTemplate.entries.filterNot { model.infinite && it == PageTemplate.CORNELL }.forEach { template ->
                                DropdownMenuItem({ Text(templateLabels[template.ordinal]) },{
                                    model.template(template)
                                    showTemplate=false
                                },trailingIcon={ if (model.pages.getOrNull(index)?.template == template.name) Icon(Icons.Default.Check,null) })
                            }
                        }
                    }
                    Action(if (dark) Icons.Default.LightMode else Icons.Default.DarkMode,"切换护眼模式") {
                        model.dark = !dark
                        desk?.home?.dark = !dark
                        desk?.visible?.forEach { it.dark = !dark; it.refresh() }
                    }
                    SettingsAction(model.settings)
                    Action(Icons.Default.Fullscreen,"全屏沉浸") { fullscreen(true) }
                }
            }
            HorizontalDivider()
        }
        if (dock == Dock.TOP) toolbox()
        Row(Modifier.fillMaxWidth().weight(1f)) {
            if (dock == Dock.LEFT) toolbox()
            PaneRow(model,Modifier.weight(1f).fillMaxHeight()) { view ->
                Column(Modifier.fillMaxSize()) {
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        key(view.book?.id) {
                            val owner = if (view === model) lifecycle else view.life
                            AndroidView(factory={InkView(it).apply { bind(view,owner) }},modifier=Modifier.fillMaxSize(),
                                update={it.update(view.revision, view.dark, view.settings.showHover, view.settings.pdfQuality)})
                        }
                        if (view === model) {
                            if (full) Surface(Modifier.align(Alignment.TopEnd).padding(14.dp),shape=CircleShape,
                                color=MaterialTheme.colorScheme.surface.copy(alpha=.82f)) {
                                Action(Icons.Default.FullscreenExit,"退出沉浸") { fullscreen(false) }
                            }
                            val hint = when {
                                model.rich?.capturing == true -> "拖动框选 PDF 原文"
                                model.rich?.placingText == true -> "点按画布放置文本框"
                                model.rich?.crop == CropMode.RECTANGLE -> "拖动图片边框或角点裁剪"
                                model.rich?.crop == CropMode.FREEHAND -> "在图片上圈出保留区域，抬笔完成"
                                else -> null
                            }
                            if (!full && hint != null) Surface(Modifier.align(Alignment.TopCenter).padding(8.dp),
                                shape=MaterialTheme.shapes.large,tonalElevation=4.dp) {
                                Row(verticalAlignment=Alignment.CenterVertically) {
                                    Text(hint,Modifier.padding(start=14.dp),style=MaterialTheme.typography.bodySmall)
                                    Action(Icons.Default.Close,"结束当前工具") {
                                        model.rich?.capturing = false
                                        model.rich?.placingText = false
                                        model.rich?.crop = null
                                        model.refresh()
                                    }
                                }
                            }
                            if (!full && pane?.tools?.tool == Tool.LASSO && pane.selected.isNotEmpty()) {
                                ElevatedCard(Modifier.align(Alignment.BottomCenter).padding(12.dp)) {
                                    Row(Modifier.horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically) {
                                        Action(Icons.Default.Close,"取消选择") { model.edit { clearSelection() } }
                                        SelectedObjectTools(model,pane)
                                        Text("拖动移位",style=MaterialTheme.typography.labelSmall)
                                        Action(Icons.Default.ZoomOut,"缩小") { model.edit { transform(scale=.9f) } }
                                        Action(Icons.Default.ZoomIn,"放大") { model.edit { transform(scale=1.1f) } }
                                        Action(Icons.AutoMirrored.Filled.RotateRight,"旋转 15 度") { model.edit { transform(radians=.2617994f) } }
                                        Box {
                                            var show by rememberSaveable { mutableStateOf(false) }
                                            Action(Icons.Default.Palette,"选区改色") { show=true }
                                            if (show) InkColorPicker("选区改色", pane.selectedInkColor(), model.palette,
                                                dismiss = { show = false },
                                                pick = { color -> model.edit { transform(color = color) } })
                                        }
                                        Action(Icons.Default.ContentCopy,"创建副本",caption="副本") {
                                            model.edit { transform(delta=Vec2(24f,24f),duplicate=true) }
                                        }
                                        Action(Icons.Default.Delete,"删除选区") { model.edit { deleteSelection() } }
                                        LayerTools(model)
                                    }
                                }
                            }
                        }
                    }
                    if (view === model && !full && model.rich?.zoom?.enabled == true)
                        ZoomDock(model,lifecycle,Modifier.fillMaxWidth().weight(.58f))
                }
            }
            if (dock == Dock.RIGHT) toolbox()
        }
        if (dock == Dock.BOTTOM) toolbox()
    }
    if (removing && !model.busy) ConfirmDelete("删除第 ${index+1} 页？",{removing=false}) { model.deletePage() }
    model.rich?.draft?.let { TextDialog(model,it) }
}

@Composable private fun Toolbox(model: NotebookModel,pane: DocumentPaneSession,revision: Int,dock: Dock,move: (Dock)->Unit) {
    val state = remember(pane,revision) { pane.tools }
    val preset = state.preset
    fun use(p: Preset) = model.setTools(state.copy(tool=Tool.INK,preset=p))
    var paletteOpen by rememberSaveable { mutableStateOf(false) }
    var docking by remember { mutableStateOf(false) }
    var favorites by remember { mutableStateOf(false) }
    val contents = @Composable {
        Action(Icons.Default.Create,"压感钢笔",state.tool==Tool.INK && preset.brush==BrushType.FOUNTAIN_PEN,caption="钢笔") {
            use(if (preset.brush==BrushType.FOUNTAIN_PEN) preset else Preset(BrushType.FOUNTAIN_PEN,if (preset.brush==BrushType.HIGHLIGHTER) Preset().color else preset.color,4f))
        }
        Action(Icons.Default.Draw,"圆珠笔",state.tool==Tool.INK && preset.brush==BrushType.BALLPOINT,caption="圆珠笔") {
            use(if (preset.brush==BrushType.BALLPOINT) preset else Preset(BrushType.BALLPOINT,if (preset.brush==BrushType.HIGHLIGHTER) Preset().color else preset.color,2.5f))
        }
        Action(Icons.Default.Brush,"荧光笔",state.tool==Tool.INK && preset.brush==BrushType.HIGHLIGHTER,caption="荧光笔") {
            use(if (preset.brush==BrushType.HIGHLIGHTER) preset else Preset(BrushType.HIGHLIGHTER,HIGHLIGHT_YELLOW,22f))
        }
        Action(Icons.Default.MoreHoriz,"虚线笔",state.tool==Tool.INK && preset.brush==BrushType.DASHED,caption="虚线笔") {
            use(if (preset.brush==BrushType.DASHED) preset else Preset(BrushType.DASHED,
                if (preset.brush==BrushType.HIGHLIGHTER) Preset().color else preset.color,3f))
        }
        Action(Icons.Default.Flare,"激光笔",state.tool==Tool.INK && preset.brush==BrushType.LASER,caption="激光笔") {
            use(if (preset.brush==BrushType.LASER) preset else Preset(BrushType.LASER,0xfff13355.toInt(),4f))
        }
        Box {
            IconButton(onClick={paletteOpen=true}) {
                Box(Modifier.size(24.dp).background(Color(preset.color),CircleShape)
                    .border(2.dp,MaterialTheme.colorScheme.outline,CircleShape).semantics { contentDescription="颜色与粗细" })
            }
            if (paletteOpen) InkColorPicker("颜色与粗细", preset.color, model.palette,
                dismiss = { paletteOpen = false }, pick = { model.setTools(state.withInkColor(it)) }) {
                Text("粗细  ${widthLabel(preset.width)}")
                val slider = rememberSliderState(value=preset.width,steps=93,trackRange=1f..48f)
                Slider(slider,{
                    val width = quantizeWidth(it)
                    slider.value = width
                    if (width != preset.width) use(preset.copy(width=width))
                },
                    modifier=Modifier.fillMaxWidth())
            }
        }
        Box {
            Action(Icons.Default.Star,"收藏预设",preset in state.favorites,caption="收藏") { favorites=true }
            DropdownMenu(favorites,{favorites=false}) {
                val saved = preset in state.favorites
                DropdownMenuItem({Text(if (saved) "取消当前收藏" else "收藏当前笔刷")},{
                    model.setTools(state.copy(favorites=if (saved) state.favorites-preset else state.favorites+preset))
                    favorites=false
                })
                state.favorites.forEach { p ->
                    val name = when (p.brush) {
                        BrushType.FOUNTAIN_PEN -> "钢笔"
                        BrushType.BALLPOINT -> "圆珠笔"
                        BrushType.HIGHLIGHTER -> "荧光笔"
                        BrushType.DASHED -> "虚线笔"
                        BrushType.LASER -> "激光笔"
                    }
                    DropdownMenuItem({Text("$name · ${widthLabel(p.width)}")},
                        {use(p);favorites=false},leadingIcon={Box(Modifier.size(18.dp).background(Color(p.color),CircleShape))})
                }
            }
        }
        Action(Icons.AutoMirrored.Filled.Backspace,"整笔擦除",state.tool==Tool.ERASER && state.eraser==EraseMode.STROKE,caption="整笔擦") {
            model.setTools(state.copy(tool=Tool.ERASER,eraser=EraseMode.STROKE))
        }
        Action(Icons.Default.ContentCut,"精准切分擦除",state.tool==Tool.ERASER && state.eraser==EraseMode.PRECISION_SPLIT,caption="切分擦") {
            model.setTools(state.copy(tool=Tool.ERASER,eraser=EraseMode.PRECISION_SPLIT))
        }
        Action(Icons.Default.Gesture,"自由套索",state.tool==Tool.LASSO,caption="套索") {
            model.setTools(state.copy(tool=Tool.LASSO))
        }
        Action(Icons.AutoMirrored.Filled.Undo,"撤销",enabled=pane.history.canUndo,caption="撤销") { model.edit { undo() } }
        Action(Icons.AutoMirrored.Filled.Redo,"重做",enabled=pane.history.canRedo,caption="重做") { model.edit { redo() } }
        Action(if (state.stylusOnly) Icons.Default.PanTool else Icons.Default.TouchApp,
            if (state.stylusOnly) "仅手写笔，点击允许手指书写" else "允许手指，点击开启防误触",state.stylusOnly,
            caption=if (state.stylusOnly) "仅笔" else "手指") {
            model.setTools(state.copy(stylusOnly= !state.stylusOnly))
        }
        Box {
            Action(Icons.Default.Tune,"笔盒停靠",caption="停靠") { docking=true }
            DropdownMenu(docking,{docking=false}) {
                Dock.entries.forEach { target -> DropdownMenuItem({Text("停靠${target.label}")},{move(target);docking=false}) }
            }
        }
    }
    Surface(color=MaterialTheme.colorScheme.surfaceContainerLow) {
        if (dock==Dock.TOP || dock==Dock.BOTTOM)
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),Arrangement.Center,Alignment.CenterVertically) { contents() }
        else Column(Modifier.fillMaxHeight().verticalScroll(rememberScrollState()),Arrangement.Center,Alignment.CenterHorizontally) { contents() }
    }
}
