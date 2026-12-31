package com.inkslate.notes

import android.graphics.Bitmap
import android.util.LruCache
import android.view.ViewConfiguration
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.inkslate.canvas.EXCERPT_NOTE_LIMIT
import com.inkslate.storage.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@Composable internal fun ExcerptButton(model: NotebookModel,finishInput: () -> Unit) {
    val state = model.rich ?: return
    val count = model.document?.excerptCount ?: 0
    BadgedBox(badge={ Badge { Text(if (count>99) "99+" else count.toString()) } }) {
        Action(Icons.Default.Link,"摘录栏 · $count 条",state.excerptPanel,!model.busy,"摘录栏") {
            finishInput()
            state.excerptBar = null
            state.excerptPanel = !state.excerptPanel
        }
    }
}

/** Thumbnails belong to the open panel. No page or full-resolution bitmap is
 * retained, and a late result cannot cross a library restore or a different panel. */
internal class ExcerptImages(private val host: InkApplication) {
    private val slots = Semaphore(2)
    private val cache = object : LruCache<String,Bitmap>(3*1024*1024) {
        override fun sizeOf(key: String,value: Bitmap) = value.allocationByteCount
    }

    suspend fun load(link: ExcerptLinkEntity): Bitmap? = withContext(Dispatchers.IO) {
        slots.withPermit {
            cache.get(link.excerptId)?.let { return@withPermit it }
            try {
                val doc = link.targetDocId
                val page = link.targetPageId
                val card = host.store.read(doc,page).scene?.cards?.find {
                    it.excerptId==link.excerptId && link.sameCard(it.link(doc,page))
                } ?: return@withPermit null
                ImageAssets(host.filesDir,doc).read(card.assetName,384).also { cache.put(link.excerptId,it) }
            } catch (e: CancellationException) { throw e }
              catch (_: Exception) { null }
              catch (_: OutOfMemoryError) { cache.evictAll(); null }
        }
    }
}

@Composable internal fun BoxScope.ExcerptPanel(model: NotebookModel) {
    val doc = model.document ?: return
    val state = model.rich ?: return
    val images = remember(doc) { ExcerptImages(model.host) }
    var entire by rememberSaveable(model.paneId) { mutableStateOf(false) }
    val current = doc.pages.getOrNull(model.index)?.sourcePdfPageIndex
    val targets = doc.excerpts
    val entries = remember(doc.pages,targets,entire,current) {
        doc.pages.flatMapIndexed { index,row ->
            val source = row.sourcePdfPageIndex
            if (source == null || (!entire && current != source)) emptyList()
            else targets[source].orEmpty().map { index+1 to it }
        }
    }
    fun dismiss() { state.excerptPanel = false }
    BackHandler { dismiss() }
    Surface(Modifier.align(Alignment.CenterEnd).widthIn(max=400.dp).fillMaxWidth(.84f).fillMaxHeight(),
        shadowElevation=10.dp,tonalElevation=2.dp) {
        Column(Modifier.padding(horizontal=14.dp)) {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                Text("摘录栏 · ${entries.size}",Modifier.weight(1f),style=MaterialTheme.typography.titleMedium)
                Action(Icons.Default.Close,"关闭摘录栏",click=::dismiss)
            }
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                FilterChip(!entire,{ entire=false },{ Text("本页摘录") })
                FilterChip(entire,{ entire=true },{ Text("全书摘录") })
            }
            if (entries.isEmpty()) {
                Text(if (entire) "还没有摘录。可用「摘录」框选 PDF 原文。" else "本页暂无摘录",
                    Modifier.padding(top=22.dp),color=MaterialTheme.colorScheme.onSurfaceVariant)
            }
            key(entire,if (entire) null else current) {
                LazyColumn(verticalArrangement=Arrangement.spacedBy(10.dp),contentPadding=PaddingValues(vertical=8.dp)) {
                    items(entries,key={ it.second.link.excerptId }) { (page,entry) ->
                        val link = entry.link
                        val bitmap by produceState<Bitmap?>(null,images,link.excerptId) { value = images.load(link) }
                        Card({
                            dismiss()
                            model.jump(link)
                        },Modifier.fillMaxWidth(),enabled=!model.busy,
                            colors=CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.surface)) {
                            Column(Modifier.padding(start=12.dp,top=12.dp,end=12.dp)) {
                                Text("第 $page 页 · ${entry.targetTitle}",maxLines=1,overflow=TextOverflow.Ellipsis,
                                    style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.primary)
                                Box(Modifier.padding(vertical=8.dp).fillMaxWidth().height(106.dp)
                                    .background(MaterialTheme.colorScheme.surfaceContainer,MaterialTheme.shapes.small),
                                    contentAlignment=Alignment.Center) {
                                    bitmap?.let { Image(it.asImageBitmap(),"第 $page 页摘录截图",Modifier.fillMaxSize()) }
                                        ?: Text("摘录预览",style=MaterialTheme.typography.labelMedium)
                                }
                                Text(link.note.ifBlank { "暂无备注" },maxLines=4,overflow=TextOverflow.Ellipsis,
                                    style=MaterialTheme.typography.bodyMedium,
                                    color=if (link.note.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant
                                        else MaterialTheme.colorScheme.onSurface)
                            }
                            ExcerptActions(model,link,false)
                        }
                    }
                }
            }
        }
    }
}

/** Use the actual measured row, including font scale. The toolbar occupies
 * only its own bounds so a tap or drag elsewhere still goes to the canvas. */
@Composable internal fun ExcerptToolbar(model: NotebookModel,bar: ExcerptBar) {
    val slop = ViewConfiguration.get(LocalContext.current).scaledDoubleTapSlop
    var settled by remember(bar) { mutableStateOf(false) }
    LaunchedEffect(bar) {
        delay(ViewConfiguration.getDoubleTapTimeout().toLong())
        settled = true
    }
    Layout(content={
        Surface(shape=MaterialTheme.shapes.large,tonalElevation=6.dp,shadowElevation=6.dp) {
            ExcerptActions(model,bar.link,true)
        }
    }) { children,bounds ->
        val gap = 6.dp.roundToPx()
        val row = children.single().measure(bounds.copy(minWidth=0,minHeight=0))
        val frame = bar.screenBounds
        val x = ((frame.l+frame.r-row.width)/2).roundToInt()
        val top = frame.t.roundToInt()-gap-row.height
        val bottom = frame.b.roundToInt()+gap
        val last = bounds.maxHeight-row.height
        val y = when {
            top >= 0 -> top.coerceAtMost(last)
            bottom <= last -> bottom.coerceAtLeast(0)
            bar.tapY > bounds.maxHeight/2 -> 0
            else -> last
        }
        layout(bounds.maxWidth,bounds.maxHeight) {
            // A magnified frame may span both edges. Don't create a new hit target
            // in the double-tap zone until the canvas has decided it was a single tap.
            if (settled || bar.tapY < y-slop || bar.tapY > y+row.height+slop)
                row.place(x.coerceIn(0,bounds.maxWidth-row.width),y)
        }
    }
}

@Composable private fun ExcerptActions(model: NotebookModel,link: ExcerptLinkEntity,floating: Boolean) {
    val space = model.desk ?: return
    val state = model.rich ?: return
    val enabled = !model.busy && !space.locked
    Row(Modifier.horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically) {
        TextButton({
            state.excerptBar = null
            state.removingExcerpt = link
        },enabled=enabled) { Text("删除",color=MaterialTheme.colorScheme.error) }
        TextButton({
            state.excerptBar = null
            state.excerptPanel = false
            space.openCard(link)
        },enabled=enabled) { Text("跳转至引用处") }
        TextButton({
            state.excerptBar = null
            model.editNote(link)
        },enabled=enabled) { Text(if (floating) "备注" else "编辑备注") }
    }
}

@Composable internal fun ExcerptDialogs(model: NotebookModel) {
    val state = model.rich ?: return
    state.detachedNote?.let { text ->
        fun dismiss() { state.detachedNote=null }
        AlertDialog(::dismiss,title={ Text("摘录备注") },
            text={ Text(text,Modifier.verticalScroll(rememberScrollState())) },
            confirmButton={ TextButton(::dismiss) { Text("关闭") } })
    }
    state.noteDraft?.let { draft ->
        fun finish() { model.finishNote(draft) }
        AlertDialog(::finish,title={ Text("摘录备注") },text={
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(draft.text,draft::change,Modifier.fillMaxWidth(),
                    enabled=!model.busy,minLines=3,maxLines=8,label={ Text("备注内容") },supportingText={
                        Text("${draft.text.codePointCount(0,draft.text.length)} / $EXCERPT_NOTE_LIMIT")
                    })
                if (draft.failed) Text("备注未能保存，请重试",color=MaterialTheme.colorScheme.error)
            }
        },confirmButton={ TextButton(::finish,enabled=!model.busy) { Text(if (draft.failed) "重试保存" else "完成") } },
            dismissButton={ if (draft.failed) TextButton({ state.noteDraft=null }) { Text("放弃未保存修改") } })
    }
    state.removingExcerpt?.let { link ->
        fun dismiss() { state.removingExcerpt=null }
        var delete by rememberSaveable(link.excerptId) { mutableStateOf(false) }
        AlertDialog(::dismiss,title={ Text("删除摘录？") },text={
            Column(Modifier.verticalScroll(rememberScrollState())) {
                for (both in listOf(false,true)) {
                    Row(Modifier.fillMaxWidth().selectable(delete==both,role=Role.RadioButton,
                        onClick={ delete=both }).padding(vertical=12.dp),
                        verticalAlignment=Alignment.CenterVertically) {
                        RadioButton(delete==both,null)
                        Spacer(Modifier.width(12.dp))
                        Text(if (both) "连同删除笔记里的摘录卡片" else "仅解除链接（保留笔记中的摘录图片）")
                    }
                }
                Text("两种操作均会移除备注且无法撤销。",style=MaterialTheme.typography.bodySmall)
            }
        },confirmButton={ TextButton({
            dismiss()
            model.desk?.unlink(link,delete)
        },enabled=!model.busy && model.desk?.locked==false) { Text(if (delete) "确认删除" else "解除链接") } },
            dismissButton={ TextButton(::dismiss) { Text("取消") } })
    }
}
