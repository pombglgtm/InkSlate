package com.inkslate.notes

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.semantics.selected
import kotlin.math.roundToInt
import com.inkslate.canvas.*
import com.inkslate.storage.DocumentEntity

internal enum class Dock(val label: String) { TOP("上边"),BOTTOM("下边"),LEFT("左边"),RIGHT("右边") }

@Composable internal fun Editor(model: NotebookModel,doc: DocumentEntity,lifecycle: EditorLifecycle,
    export: (ExportRequest) -> Unit) {
    Box(Modifier.fillMaxSize()) {
        EditorContent(model,doc,lifecycle,export)
        if (model.rich?.excerptPanel == true && !model.immersive) ExcerptPanel(model)
        model.rich?.draft?.let { TextPanel(model,it) }
        ExcerptDialogs(model)
    }
}

@Composable private fun EditorContent(model: NotebookModel,doc: DocumentEntity,lifecycle: EditorLifecycle,
    export: (ExportRequest) -> Unit) {
    val dock = model.settings.dock
    val rev = model.revision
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
            if (pane != null) Toolbox(model,pane,rev,dock,model.settings::changeDock)
            else if (dock == Dock.LEFT || dock == Dock.RIGHT) Spacer(Modifier.width(48.dp))
            else Spacer(Modifier.height(48.dp))
        }
    }
    Column(Modifier.fillMaxSize()) {
        if (!full) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val narrow = maxWidth < 540.dp
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    Action(Icons.AutoMirrored.Filled.ArrowBack,"返回书库") { leave() }
                    val center = if (narrow) Modifier.weight(1f).horizontalScroll(rememberScrollState()) else Modifier.weight(1f)
                    Row(center,verticalAlignment=Alignment.CenterVertically) {
                        val desk = model.desk
                        if (desk != null) {
                            TabBar(desk,if (narrow) Modifier.widthIn(max=122.dp) else Modifier.weight(2f))
                            val vertical = desk.orientation == SplitOrientation.VERTICAL
                            Action(if (vertical) Icons.Default.HorizontalSplit else Icons.Default.VerticalSplit,
                                if (vertical) "上下分屏" else "左右分屏",desk.paired,caption="双开") {
                                lifecycle.finishInput()
                                if (desk.paired) desk.toggle() else desk.choosing = true
                            }
                        } else Text(doc.title,(if (narrow) Modifier.widthIn(max=112.dp) else Modifier.weight(1f)).padding(horizontal=4.dp),
                            style=MaterialTheme.typography.titleMedium,maxLines=1,overflow=TextOverflow.Ellipsis)
                        Row(if (narrow) Modifier else Modifier.weight(4f).horizontalScroll(rememberScrollState()),
                            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.End) {
                            DocumentTools(model,doc,lifecycle::finishInput)
                            if (model.pdf != null) Action(Icons.Default.Crop,"摘录框选",model.rich?.capturing==true,
                                enabled=!model.busy,caption="摘录") {
                                lifecycle.finishInput()
                                model.rich?.let { it.zoom.close(); it.capturing = !it.capturing; it.placingText = false }
                                model.document?.updateWindows()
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
                                Action(Icons.Default.ChevronRight,"下一页",enabled=index+1<total) { lifecycle.finishInput(); model.jump(index+1) }
                            }
                        }
                    }
                    if (!model.infinite) {
                        PagePosition(model,lifecycle::finishInput)
                        val marked = model.pages.getOrNull(index)?.bookmarked == true
                        Action(if (marked) Icons.Default.Bookmark else Icons.Default.BookmarkBorder,
                            if (marked) "移除本页书签" else "添加本页书签",selected=marked,
                            enabled=!model.busy && index in model.pages.indices,click=model::toggleBookmark)
                    }
                    Action(Icons.Default.Fullscreen,"全屏沉浸") { fullscreen(true) }
                    MoreTools(model,doc,export,lifecycle::finishInput)
                }
            }
            HorizontalDivider()
        }
        if (dock == Dock.TOP) toolbox()
        Row(Modifier.fillMaxWidth().weight(1f)) {
            if (dock == Dock.LEFT) toolbox()
            PaneSplit(model,Modifier.weight(1f).fillMaxHeight()) { view ->
                Column(Modifier.fillMaxSize()) {
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        key(view.paneId) {
                            val owner = if (view === model) lifecycle else view.life
                            AndroidView(factory={InkView(it).apply { bind(view,owner) }},modifier=Modifier.fillMaxSize(),
                                update={it.update(view.revision,view.dark,view.settings.showHover,
                                    view.settings.pdfQuality,view.settings.pdfNight,view.settings.showExcerptFrames)})
                        }
                        if (view === model) {
                            model.rich?.excerptBar?.let { ExcerptToolbar(model,it) }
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
                            if (hint == null && model.rich?.excerptBar == null) {
                                val stacked = model.desk?.let { it.paired && it.orientation==SplitOrientation.VERTICAL } == true
                                ZoomReset(model,lifecycle,Modifier.align(if (stacked) Alignment.TopStart else Alignment.TopEnd))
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
                        ZoomDock(model,lifecycle,Modifier.fillMaxWidth().weight(
                            if (model.desk?.paired == true && model.desk?.orientation == SplitOrientation.VERTICAL) .9f else .58f))
                }
            }
            if (dock == Dock.RIGHT) toolbox()
        }
        if (dock == Dock.BOTTOM) toolbox()
    }
}

@Composable internal fun ZoomReset(model: NotebookModel,lifecycle: EditorLifecycle,modifier: Modifier = Modifier) {
    val percent = model.zoomPercent ?: return
    if (model.immersive || model.infinite || model.busy) return
    Surface(onClick=lifecycle::resetViewport,modifier=modifier.padding(8.dp).heightIn(min=48.dp),
        shape=CircleShape,tonalElevation=3.dp,shadowElevation=1.dp) {
        Box(contentAlignment=Alignment.Center) {
            Text("$percent% · 复位",Modifier.padding(horizontal=12.dp),
                style=MaterialTheme.typography.labelLarge,maxLines=1)
        }
    }
}

@Composable private fun Toolbox(model: NotebookModel,pane: DocumentPaneSession,revision: Int,dock: Dock,move: (Dock)->Unit) {
    val state = remember(pane,revision) { pane.tools }
    val preset = state.preset
    fun use(p: Preset) = model.setTools(pane.tools.copy(tool=Tool.INK,preset=p))
    var paletteOpen by rememberSaveable { mutableStateOf(false) }
    var editingSlot by rememberSaveable { mutableStateOf<Int?>(null) }
    val colors = model.settings.quickColors
    fun openPalette(slot: Int?) { editingSlot=slot; paletteOpen=true }
    fun applyColor(color: Int) {
        model.active?.tools?.let { model.setTools(it.withInkColor(color)) }
    }
    var docking by remember { mutableStateOf(false) }
    var favorites by remember { mutableStateOf(false) }
    val contents = @Composable {
        @Composable fun brush(type: BrushType,icon: androidx.compose.ui.graphics.vector.ImageVector,name: String) {
            Action(icon,if (type == BrushType.FOUNTAIN_PEN) "压感钢笔" else name,
                state.tool==Tool.INK && preset.brush==type,caption=name) { model.selectBrush(type) }
        }
        brush(BrushType.FOUNTAIN_PEN,Icons.Default.Create,"钢笔")
        brush(BrushType.BALLPOINT,Icons.Default.Draw,"圆珠笔")
        brush(BrushType.HIGHLIGHTER,Icons.Default.Brush,"荧光笔")
        TapeButton(model,state.tool == Tool.TAPE)
        brush(BrushType.DASHED,Icons.Default.MoreHoriz,"虚线笔")
        brush(BrushType.LASER,Icons.Default.Flare,"激光笔")
        QuickPens(preset,colors,::applyColor,::openPalette,::use)
        Box {
            Action(Icons.Default.Palette,"颜色与粗细",caption="调色") { openPalette(null) }
            val slot = editingSlot
            if (paletteOpen) InkColorPicker(slot?.let { "自定义快捷色 ${it+1}" } ?: "颜色与粗细",
                slot?.let(colors::get) ?: preset.color,model.palette,
                dismiss = { paletteOpen = false }, pick = { color ->
                    if (slot != null) model.settings.setQuickColor(slot,color)
                    applyColor(color)
                }, saveToPalette = slot == null) {
                if (slot != null) TextButton(onClick = {
                    model.settings.resetQuickColors()
                    paletteOpen = false
                }) { Text("恢复默认 4 色") }
                Text("粗细  ${widthLabel(preset.width)}")
                val slider = rememberSliderState(value=preset.width,steps=93,trackRange=1f..48f)
                SideEffect { slider.value = preset.width }
                Slider(slider,{
                    val width = quantizeWidth(it)
                    slider.value = width
                    if (width != pane.tools.preset.width) use(pane.tools.preset.copy(width=width))
                },
                    modifier=Modifier.fillMaxWidth().semantics { contentDescription="笔刷粗细" })
                if (preset.brush == BrushType.FOUNTAIN_PEN || preset.brush == BrushType.BALLPOINT)
                    StabilizerOptions(model.settings)
                if (preset.brush == BrushType.HIGHLIGHTER) {
                    val straight = model.settings.highlighterStraighten
                    Row(Modifier.fillMaxWidth().heightIn(min=48.dp).toggleable(straight,role=Role.Switch,
                        onValueChange=model.settings::changeStraighten),verticalAlignment=Alignment.CenterVertically) {
                        Text("荧光笔自动拉直",Modifier.weight(1f))
                        Switch(straight,null)
                    }
                    val percent = (preset.markerOpacity*100).roundToInt()
                    Text("荧光笔透明度  $percent%")
                    val opacity = rememberSliderState(value=percent.toFloat(),steps=49,trackRange=15f..65f)
                    SideEffect { opacity.value=percent.toFloat() }
                    Slider(opacity,{ value ->
                        val next = value.roundToInt().coerceIn(15,65)
                        opacity.value = next.toFloat()
                        if (percent != next) use(pane.tools.preset.copy(markerOpacity=next/100f))
                    },modifier=Modifier.fillMaxWidth().semantics { contentDescription="荧光笔透明度" })
                }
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
                    val alpha = if (p.brush == BrushType.HIGHLIGHTER) " · ${(p.markerOpacity*100).roundToInt()}%" else ""
                    DropdownMenuItem({Text("$name · ${widthLabel(p.width)}$alpha")},
                        {use(p);favorites=false},leadingIcon={Box(Modifier.size(18.dp).background(Color(p.color),CircleShape))})
                }
            }
        }
        EraserButton(model,state,EraseMode.STROKE)
        EraserButton(model,state,EraseMode.PRECISION_SPLIT)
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

@Composable private fun QuickPens(
    preset: Preset,colors: List<Int>,pick: (Int) -> Unit,edit: (Int) -> Unit,use: (Preset) -> Unit
) {
    colors.forEachIndexed { i,color ->
        val current = preset.color == color
        Box(Modifier.size(48.dp).clip(CircleShape).combinedClickable(
            role=Role.Button,hapticFeedbackEnabled=false,
            onLongClickLabel="自定义快捷色 ${i+1}",onLongClick={ edit(i) },
            onClick={ if (current) edit(i) else pick(color) }
        ).semantics { contentDescription="快捷颜色 ${rgbHex(color)}"; selected=current },
            contentAlignment=Alignment.Center) {
            Box(Modifier.size(30.dp).border(if (current) 2.dp else 1.dp,
                if (current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                CircleShape).padding(4.dp).background(Color(color),CircleShape))
        }
    }
    val widths = when (preset.brush) {
        BrushType.HIGHLIGHTER -> listOf(12f,22f,32f)
        BrushType.BALLPOINT -> listOf(1f,2.5f,5f)
        BrushType.DASHED -> listOf(1.5f,3f,6f)
        else -> listOf(2f,4f,8f)
    }
    widths.forEachIndexed { i,value ->
        val current = value == preset.width
        IconButton({ use(preset.copy(width=value)) },Modifier.semantics {
            contentDescription="快捷粗细 ${widthLabel(value)}"; selected=current
        },colors=IconButtonDefaults.iconButtonColors(containerColor=if (current)
            MaterialTheme.colorScheme.primaryContainer else Color.Transparent)) {
            Column(horizontalAlignment=Alignment.CenterHorizontally) {
                Box(Modifier.height(14.dp),contentAlignment=Alignment.Center) {
                    Box(Modifier.width(23.dp).height((2+3*i).dp).background(LocalContentColor.current,CircleShape))
                }
                Text(widthLabel(value),style=MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable private fun TapeButton(model: NotebookModel,selected: Boolean) {
    var open by remember(model,selected) { mutableStateOf(false) }
    val settings = model.settings
    val tape = settings.writing.tape
    Box {
        Action(Icons.Default.LinearScale,"复习胶带",selected,caption="胶带") {
            model.active?.tools?.let { current ->
                if (current.tool == Tool.TAPE) open=true
                else model.setTools(current.copy(tool=Tool.TAPE))
            }
        }
        if (selected) Box(Modifier.align(Alignment.TopEnd).size(10.dp).background(Color(tape.color),CircleShape))
        DropdownMenu(open,{open=false}) {
            Column(Modifier.width(264.dp).padding(horizontal=14.dp,vertical=6.dp)) {
                Text("复习胶带",style=MaterialTheme.typography.titleMedium)
                Text("划一下盖住，轻点掀开或盖回。",style=MaterialTheme.typography.bodySmall)
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                    for ((color,name) in TapePreset.colors) {
                        val chosen = color==tape.color
                        IconButton({settings.changeTape(tape.copy(color=color))},Modifier.size(48.dp).semantics {
                            this.selected=chosen
                            contentDescription="胶带颜色 · $name"
                        }) {
                            Box(Modifier.size(32.dp).background(Color(color),CircleShape),contentAlignment=Alignment.Center) {
                                if (chosen) Icon(Icons.Default.Check,null,tint=Color(0xff142637))
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                    for ((i,value) in TapePreset.widths.withIndex()) {
                        FilterChip(tape.width==value,{ settings.changeTape(tape.copy(width=value)) },
                            { Text(listOf("窄","中","宽")[i]+" "+value.toInt()) })
                    }
                }
                Row(horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                    for (style in TapeStyle.entries) FilterChip(tape.style==style,
                        { settings.changeTape(tape.copy(style=style)) },
                        { Text(if (style==TapeStyle.SOLID) "纯色" else "斜纹") })
                }
            }
        }
    }
}

@Composable internal fun EraserButton(model: NotebookModel,tools: PenBox,mode: EraseMode) {
    val selected = tools.tool == Tool.ERASER && tools.eraser == mode
    var open by remember(model,selected) { mutableStateOf(false) }
    val whole = mode == EraseMode.STROKE
    fun setRadius(radius: Float) {
        val value = radius.roundToInt().toFloat().coerceIn(Eraser.MIN_RADIUS,Eraser.MAX_RADIUS)
        model.active?.tools?.let { if (value != it.eraserRadius) model.setTools(it.copy(eraserRadius=value)) }
    }
    Box {
        Action(if (whole) Icons.AutoMirrored.Filled.Backspace else Icons.Default.ContentCut,
            if (whole) "整笔擦除" else "精准切分擦除",selected,caption=if (whole) "整笔擦" else "切分擦") {
            model.active?.tools?.let { current ->
                if (current.tool == Tool.ERASER && current.eraser == mode) open = true
                else model.setTools(current.copy(tool=Tool.ERASER,eraser=mode))
            }
        }
        if (tools.highlighterOnly) Badge(Modifier.align(Alignment.TopEnd)) { Text("荧") }
        DropdownMenu(open,{ open=false }) {
            Column(Modifier.width(264.dp).padding(horizontal=16.dp,vertical=4.dp)) {
                Text("橡皮半径  ${tools.eraserRadius.roundToInt()}",style=MaterialTheme.typography.titleMedium)
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                    for ((name,radius) in listOf("小" to Eraser.SMALL,"中" to Eraser.MEDIUM,"大" to Eraser.LARGE)) {
                        FilterChip(tools.eraserRadius == radius,{ setRadius(radius) },{ Text(name) })
                    }
                }
                val slider = rememberSliderState(value=tools.eraserRadius,steps=61,
                    trackRange=Eraser.MIN_RADIUS..Eraser.MAX_RADIUS)
                SideEffect { slider.value=tools.eraserRadius }
                Slider(slider,{ slider.value=it; setRadius(it) },
                    modifier=Modifier.fillMaxWidth().semantics { contentDescription="橡皮半径" })
                Row(Modifier.fillMaxWidth().heightIn(min=48.dp).toggleable(tools.highlighterOnly,role=Role.Switch) {
                    enabled -> model.active?.tools?.let { model.setTools(it.copy(highlighterOnly=enabled)) }
                },verticalAlignment=Alignment.CenterVertically) {
                    Text("仅擦荧光笔",Modifier.weight(1f))
                    Switch(tools.highlighterOnly,null)
                }
            }
        }
    }
}
