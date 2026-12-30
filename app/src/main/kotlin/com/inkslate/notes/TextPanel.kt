package com.inkslate.notes

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.inkslate.canvas.*
import com.inkslate.pdf.PdfNight
import com.inkslate.pdf.RichDrawing
import com.inkslate.pdf.color
import kotlin.math.*

/** In the editor window, with a fixed input area independent of the scrollable controls. */
@Composable internal fun TextPanel(model: NotebookModel,draft: TextDraft) = key(draft.element.id) {
    val initial = draft.element
    var content by rememberSaveable(stateSaver=TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(initial.markdownText,TextRange(initial.markdownText.length)))
    }
    var tooLong by rememberSaveable { mutableStateOf(false) }
    var color by rememberSaveable { mutableIntStateOf(initial.colorArgb) }
    var font by rememberSaveable { mutableFloatStateOf(initial.fontSize) }
    var alignment by rememberSaveable { mutableStateOf(initial.alignment) }
    var fill by rememberSaveable { mutableStateOf(initial.fill) }
    var border by rememberSaveable { mutableStateOf(initial.border) }
    var palette by rememberSaveable { mutableStateOf(false) }
    var preview by rememberSaveable { mutableStateOf(false) }
    val edited = initial.copy(markdownText=content.text,fontSize=font,colorArgb=color,
        alignment=alignment,fill=fill,border=border)
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    fun change(value: TextFieldValue) {
        tooLong = value.text.length > MAX_TEXT_LENGTH
        if (!tooLong || value.text.length < content.text.length) content = value
    }
    fun close() { model.rich?.draft=null }
    BackHandler { if (preview) preview=false else close() }
    LaunchedEffect(preview) {
        if (!preview) {
            withFrameNanos { }
            focus.requestFocus()
        }
    }
    val pdf = model.pages.firstOrNull { it.id==draft.pageId }?.sourcePdfPageIndex != null
    val dark = model.dark && (!pdf || model.settings.pdfNight == PdfNight.SMART)
    BoxWithConstraints(Modifier.fillMaxSize().imePadding()) {
        // Tapping the visible sheet dismisses the keyboard, never the draft or a page.
        Spacer(Modifier.matchParentSize().background(Color.Black.copy(alpha=.08f)).pointerInput(keyboard) {
            detectTapGestures { keyboard?.hide() }
        })
        val side = maxWidth >= 520.dp && maxWidth > maxHeight
        val height = if (side) maxHeight else minOf(420.dp,maxHeight*.8f,
            maxOf(256.dp,maxHeight*.56f))
        val tight = height < 164.dp
        val compact = height < 242.dp
        val expanded = height >= 338.dp
        // In a pair keep the edited pane in view, whichever pane owns the draft.
        val leading = side && model.desk?.right?.let { it == model.book?.id } == true
        val shape = when {
            leading -> RoundedCornerShape(topEnd=20.dp,bottomEnd=20.dp)
            side -> RoundedCornerShape(topStart=20.dp,bottomStart=20.dp)
            else -> RoundedCornerShape(topStart=20.dp,topEnd=20.dp)
        }
        val panel = if (side) Modifier.align(if (leading) Alignment.CenterStart else Alignment.CenterEnd)
            .width((maxWidth*.46f).coerceIn(minOf(maxWidth*.49f,340.dp),480.dp))
            else Modifier.align(Alignment.BottomCenter).fillMaxWidth()
        Surface(panel.height(height).semantics { paneTitle="文本框编辑" },shape=shape,
            tonalElevation=4.dp,shadowElevation=8.dp) {
            Column(Modifier.fillMaxSize().padding(horizontal=12.dp)) {
                val markdown = @Composable {
                    for (button in MarkdownInsert.entries) TextButton(onClick={
                        change(button.apply(content))
                        if (preview) preview=false else focus.requestFocus()
                    },contentPadding=PaddingValues(horizontal=8.dp)) { Text(button.label) }
                }
                val styles = @Composable {
                    CardStyles(alignment,{ alignment=it },fill,{ fill=it },border,{ border=!border })
                }
                val tools = @Composable {
                    ToolRow {
                        if (!expanded) markdown()
                        TextButton({ font=(font-1f).coerceIn(6f,144f) },enabled=font>6f) { Text("A-") }
                        Text("字号  ${font.roundToInt()}",style=MaterialTheme.typography.labelLarge)
                        TextButton({ font=(font+1f).coerceIn(6f,144f) },enabled=font<144f) { Text("A+") }
                        val slider = rememberSliderState(value=font.coerceIn(6f,144f),trackRange=6f..144f)
                        SideEffect { slider.value=font.coerceIn(6f,144f) }
                        Slider(slider,{
                            font=it.roundToInt().toFloat().coerceIn(6f,144f)
                            slider.value=font
                        },Modifier.width(128.dp).semantics { contentDescription="字号调节" })
                        TextButton(onClick={palette=true}) {
                            Box(Modifier.size(18.dp).background(Color(color),CircleShape)
                                .border(1.dp,MaterialTheme.colorScheme.outline,CircleShape))
                            Spacer(Modifier.width(6.dp))
                            Text("文字颜色")
                        }
                        if (compact) styles()
                    }
                }
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    TextButton(onClick=::close) { Text("取消") }
                    // With a very short IME viewport keep the edit line at full height.
                    if (tight) Box(Modifier.weight(1f)) { tools() }
                    else Text(if (draft.original == null) "插入文本" else "编辑文本",
                        Modifier.weight(1f),style=MaterialTheme.typography.titleSmall,maxLines=1)
                    Action(if (preview) Icons.Default.Edit else Icons.Default.Visibility,
                        if (preview) "返回输入" else "预览文本",preview) {
                        preview=!preview
                        if (preview) keyboard?.hide()
                    }
                    Button(onClick={ model.saveText(edited) },enabled=content.text.isNotBlank() &&
                        content.text.length<=MAX_TEXT_LENGTH && !model.busy,
                        contentPadding=PaddingValues(horizontal=14.dp)) { Text("保存文本") }
                }
                if (tooLong && !compact) Text("内容过长，本次输入未加入。请分成多个文本框。",
                    style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.error)
                if (!preview) OutlinedTextField(content,::change,Modifier.fillMaxWidth().weight(1f)
                    .focusRequester(focus),isError=tooLong,label={ Text(if (tooLong && compact) "内容过长，未加入" else "Markdown") },
                    placeholder={ Text("# 标题\n- [ ] 要完成的事") })
                if (preview || height >= 460.dp) {
                    val area = if (preview) Modifier.weight(1f) else Modifier.height(120.dp)
                    TextPreview(edited,dark,area.fillMaxWidth().padding(vertical=6.dp))
                }
                if (expanded) ToolRow { markdown() }
                if (!tight) tools()
                if (!compact) ToolRow { styles() }
            }
        }
    }
    if (palette) InkColorPicker("文字颜色",color,model.palette,{ palette=false },{ color=it })
}

@Composable private fun ToolRow(content: @Composable RowScope.()->Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        verticalAlignment=Alignment.CenterVertically,content=content)
}

@Composable private fun CardStyles(alignment: TextAlignment,align: (TextAlignment)->Unit,
    fill: NoteFill,choose: (NoteFill)->Unit,border: Boolean,toggle: ()->Unit) {
    for (position in TextAlignment.entries) {
        val (icon,label) = when (position) {
            TextAlignment.LEFT -> Icons.AutoMirrored.Filled.FormatAlignLeft to "左对齐"
            TextAlignment.CENTER -> Icons.Default.FormatAlignCenter to "居中"
            TextAlignment.RIGHT -> Icons.AutoMirrored.Filled.FormatAlignRight to "右对齐"
        }
        Action(icon,label,alignment==position) { align(position) }
    }
    FilterChip(border,toggle,{ Text("边框") })
    for (option in NoteFill.entries) {
        val label = when (option) {
            NoteFill.TRANSPARENT -> "透明"
            NoteFill.BUTTER -> "浅黄"
            NoteFill.MINT -> "薄荷"
            NoteFill.SKY -> "浅蓝"
            NoteFill.ROSE -> "浅粉"
        }
        val active=option==fill
        IconButton(onClick={choose(option)},modifier=Modifier.semantics {
            contentDescription="底色 · $label"
            selected=active
        }) {
            Box(Modifier.size(26.dp).background(Color(option.color() ?: 0xffffffff.toInt()),CircleShape)
                .border(if (active) 2.dp else 1.dp,if (active) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.outline,CircleShape),contentAlignment=Alignment.Center) {
                if (option==NoteFill.TRANSPARENT || active)
                    Icon(if (option==NoteFill.TRANSPARENT) Icons.Default.Block else Icons.Default.Check,null,
                        Modifier.size(16.dp),tint=Color(0xff253750))
            }
        }
    }
}

@Composable private fun TextPreview(edited: TextElement,dark: Boolean,modifier: Modifier) {
    Canvas(modifier.background(if (dark) Color(0xff22282f) else Color(0xfffffefa))) {
        drawIntoCanvas {
            val g = it.nativeCanvas
            val saved = g.save()
            try {
                val scale = min(size.width/max(1f,edited.width),size.height/max(1f,edited.height))
                g.translate((size.width-scale*edited.width)/2,(size.height-scale*edited.height)/2)
                g.scale(scale,scale)
                g.translate(-edited.x,-edited.y)
                RichDrawing.text(g,edited.copy(rotation=0f),inkColor(edited.colorArgb,dark),dark)
            } finally { g.restoreToCount(saved) }
        }
    }
}
