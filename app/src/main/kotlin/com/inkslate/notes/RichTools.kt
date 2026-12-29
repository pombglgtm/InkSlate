package com.inkslate.notes

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.dp
import com.inkslate.canvas.*
import com.inkslate.pdf.RichDrawing
import kotlin.math.*

@Composable internal fun InsertTools(model: NotebookModel,finish: () -> Unit) {
    val state = model.rich ?: return
    var document by rememberSaveable { mutableStateOf<String?>(null) }
    var page by rememberSaveable { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(OpenDocument()) { result ->
        val doc = document
        val id = page
        document = null
        page = null
        if (doc != null && id != null && result != null) model.insertImage(doc,id,result)
    }
    val ready = !model.busy && model.active != null
    Action(Icons.Default.TextFields,"插入文本",selected=state.placingText,enabled=ready,caption="文本") {
        finish()
        val placing = !state.placingText
        model.active?.let {
            model.setTools(it.tools.copy(tool=Tool.LASSO))
            it.clearSelection()
        }
        state.placingText = placing
    }
    Action(Icons.Default.AddPhotoAlternate,"插入图片",enabled=ready && document==null,caption="图片") {
        finish()
        document = model.book?.id
        page = model.active?.pageId
        try { picker.launch(arrayOf("image/*")) }
        catch (_: Exception) {
            document = null
            page = null
            model.message = "无法打开图片选择器"
        }
    }
    Action(Icons.Default.ContentPaste,"粘贴",enabled=ready && state.clipboard!=null,caption="粘贴") {
        finish()
        model.paste()
    }
}

@Composable internal fun SelectedObjectTools(model: NotebookModel,pane: DocumentPaneSession) {
    val state = model.rich ?: return
    when (val item = pane.selectedBox()) {
        is TextElement -> Action(Icons.Default.Edit,"编辑文本",caption="编辑") {
            model.beginText(pane,item.frame.center,item)
        }
        is ExcerptCardElement -> Action(Icons.Default.Link,"回到原文",caption="原文") {
            model.desk?.follow(model,item)
        }
        is ImageElement -> {
            fun crop(value: CropMode) {
                state.crop = value.takeIf { it != state.crop }
                model.refresh()
            }
            Action(Icons.Default.Crop,"矩形裁剪",state.crop==CropMode.RECTANGLE,caption="矩形") {
                crop(CropMode.RECTANGLE)
            }
            Action(Icons.Default.Gesture,"自由套索裁剪",state.crop==CropMode.FREEHAND,caption="自由裁") {
                crop(CropMode.FREEHAND)
            }
            if (state.crop != null) Action(Icons.Default.Done,"完成裁剪",caption="完成") {
                state.crop = null
                model.refresh()
            }
            Action(Icons.Default.Restore,"还原整图",enabled=item.cropRect!=null || item.cropPolygon!=null,caption="还原") {
                state.crop = null
                model.edit { updateElement(item.copy(cropRect=null,cropPolygon=null)) }
            }
            Action(Icons.Default.Refresh,"重试加载图片",caption="重试") { state.images.retry() }
        }
        else -> Unit
    }
}

@Composable internal fun LayerTools(model: NotebookModel) {
    Action(Icons.Default.FlipToFront,"置于顶层",caption="置顶") { model.edit { reorder(LayerStep.FRONT) } }
    Action(Icons.Default.ArrowUpward,"上移一层",caption="上移") { model.edit { reorder(LayerStep.UP) } }
    Action(Icons.Default.ArrowDownward,"下移一层",caption="下移") { model.edit { reorder(LayerStep.DOWN) } }
    Action(Icons.Default.FlipToBack,"置于底层",caption="置底") { model.edit { reorder(LayerStep.BACK) } }
    Action(Icons.Default.FileCopy,"复制到剪贴板",caption="复制") { model.copySelection(cut=false) }
    Action(Icons.Default.ContentCut,"剪切到剪贴板",caption="剪切") { model.copySelection(cut=true) }
}

@Composable internal fun TextDialog(model: NotebookModel,draft: TextDraft) {
    val initial = draft.element
    var content by rememberSaveable(initial.id) { mutableStateOf(initial.markdownText) }
    var tooLong by rememberSaveable(initial.id) { mutableStateOf(false) }
    var color by rememberSaveable(initial.id) { mutableIntStateOf(initial.colorArgb) }
    var font by rememberSaveable(initial.id) { mutableFloatStateOf(initial.fontSize) }
    var palette by rememberSaveable { mutableStateOf(false) }
    val edited = initial.copy(markdownText=content,fontSize=font,colorArgb=color)
    val close = { model.rich?.draft = null }
    if (palette) {
        InkColorPicker("文字颜色",color,model.palette,{ palette=false },{ color=it })
        return
    }
    AlertDialog(
        onDismissRequest=close,
        title={ Text(if (draft.original == null) "插入文本" else "编辑文本") },
        text={
            Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(content,{
                    tooLong = it.length > 32768 && it.length >= content.length
                    if (!tooLong) content = it
                },Modifier.fillMaxWidth(),isError=tooLong,
                    label={Text("Markdown")},minLines=3,maxLines=7,
                    placeholder={Text("# 标题\n- [ ] 要完成的事")})
                if (tooLong) Text("内容过长，本次输入未加入。请分成多个文本框。",
                    style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.error)
                Text("# 标题   **粗体**   *斜体*   - 列表   - [ ] 待办",
                    style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    Text("字号  ${font.roundToInt()}",Modifier.weight(1f))
                    TextButton(onClick={palette=true}) {
                        Box(Modifier.size(18.dp).background(Color(color),CircleShape)
                            .border(1.dp,MaterialTheme.colorScheme.outline,CircleShape))
                        Spacer(Modifier.width(6.dp))
                        Text("文字颜色")
                    }
                }
                val slider = rememberSliderState(value=font.coerceIn(6f,144f),trackRange=6f..144f)
                Slider(slider,{ slider.value=it; font=it.roundToInt().toFloat() },Modifier.fillMaxWidth())
                Text("预览 · 拖动选框角点可调整宽高",style=MaterialTheme.typography.labelMedium)
                Canvas(Modifier.fillMaxWidth().height(112.dp).background(Color(0xfffffefa))) {
                    drawIntoCanvas {
                        val g = it.nativeCanvas
                        val saved = g.save()
                        try {
                            val scale = min(size.width/max(1f,edited.width),size.height/max(1f,edited.height))
                            g.scale(scale,scale)
                            g.translate(-edited.x,-edited.y)
                            RichDrawing.text(g,edited.copy(rotation=0f))
                        } finally { g.restoreToCount(saved) }
                    }
                }
            }
        },
        confirmButton={ TextButton(onClick={ model.saveText(edited) },enabled=content.isNotBlank() && !model.busy) {
            Text("保存文本")
        } },
        dismissButton={ TextButton(onClick=close) { Text("取消") } }
    )
}
