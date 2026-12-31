package com.inkslate.notes

import android.graphics.Bitmap
import androidx.compose.runtime.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.inkslate.canvas.*
import com.inkslate.storage.ImageAssets
import com.inkslate.storage.ExcerptLinkEntity
import java.io.Closeable
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlin.math.*

/** A pane can leave composition while its peer edits the very same element.
 * Keep its unsaved input here and the original identity for saveText's conflict check. */
internal class TextDraft(val pageId: String,val element: TextElement,val original: TextElement?) {
    val input = mutableStateOf(TextFieldValue(element.markdownText,TextRange(element.markdownText.length)))
    val color = mutableIntStateOf(element.colorArgb)
    val font = mutableFloatStateOf(element.fontSize)
    val alignment = mutableStateOf(element.alignment)
    val fill = mutableStateOf(element.fill)
    val border = mutableStateOf(element.border)
}
internal data class ExcerptBar(val link: ExcerptLinkEntity,val screenBounds: Bounds,
                               val tapY: Float = screenBounds.center.y)
internal enum class CropMode { RECTANGLE, FREEHAND }
internal enum class BoardView { HOME, CONTENT }

/** View-local editing state. The document owns the decoded images and their lifetime. */
internal class RichSession(val assets: ImageAssets,val images: SceneImages) : Closeable {
    val zoom = ZoomSession()
    val laser = LaserTrails()
    var clipboard by mutableStateOf<PaneSelection?>(null)
    var capturing by mutableStateOf(false)
    var excerptBar by mutableStateOf<ExcerptBar?>(null)
    var detachedNote by mutableStateOf<String?>(null)
    var noteDraft by mutableStateOf<ExcerptNoteDraft?>(null)
    var removingExcerpt by mutableStateOf<ExcerptLinkEntity?>(null)
    var excerptPanel by mutableStateOf(false)
    var highlight: Pair<String,Bounds>? = null
    var placingText by mutableStateOf(false)
    var draft by mutableStateOf<TextDraft?>(null)
    var pagePicker by mutableStateOf(false)
    var exportPicker by mutableStateOf(false)
    var crop by mutableStateOf<CropMode?>(null)
    var reconciled = false
    var boardView: BoardView? = null
    var focusCard: ExcerptCardElement? = null
    var focusText: Pair<String,Int>? = null

    fun resetPage(visiblePage: String? = null) {
        zoom.reset()
        clearPage(visiblePage)
    }

    private fun clearPage(visiblePage: String?) {
        pagePicker = false
        capturing = false
        excerptBar = null
        detachedNote = null
        highlight = null
        // Continuous scroll focus is published after the save barrier. A tap on
        // a visible neighbour can already have opened that page's text editor.
        if (visiblePage == null) placingText = false
        if (draft?.pageId != visiblePage) draft = null
        crop = null
        boardView = null
        focusCard = null
        focusText = null
    }

    override fun close() {
        zoom.close()
        clearPage(null)
        laser.clear()
        clipboard = null
    }
}

internal fun DocumentPaneSession.nextLayer() =
    (scene.elements.maxOfOrNull { it.zIndex } ?: -1).coerceAtMost(Int.MAX_VALUE-1)+1

internal fun DocumentPaneSession.center(infinite: Boolean): Vec2 {
    val p = viewportSize?.let { viewport.world(it*.5f) }
    if (infinite) return p ?: Vec2(0f,0f)
    return if (p == null) Vec2(scene.width/2,scene.height/2)
        else Vec2(p.x.coerceIn(0f,scene.width),p.y.coerceIn(0f,scene.height))
}

internal fun DocumentPaneSession.place(point: Vec2,w: Float,h: Float,infinite: Boolean): Bounds {
    val left = if (infinite) point.x else point.x.coerceIn(0f,max(0f,scene.width-w))
    val top = if (infinite) point.y else point.y.coerceIn(0f,max(0f,scene.height-h))
    return Bounds(left,top,left+w,top+h)
}

/** One conflated IO decoder and byte-bounded LRU shared by both views of this document.
 * The graphics thread only performs in-memory lookups. An evicted bitmap can still be on screen. */
internal class SceneImages(
    private val decode: (String,Int) -> Bitmap,
    private val changed: (failed: Boolean) -> Unit
) : Closeable {
    constructor(files: ImageAssets,changed: (Boolean) -> Unit) : this(files::read,changed)
    private data class Entry(val edge: Int,val image: Bitmap)
    private val scope = CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val requests = Channel<Unit>(Channel.CONFLATED)
    private val windows = mutableMapOf<Any,Map<String,Int>>()
    private var wanted = emptyMap<String,Int>()
    private val cache = LinkedHashMap<String,Entry>(16,.75f,true)
    private val maximum = min(32L*1024*1024,Runtime.getRuntime().maxMemory()/12)
    private var bytes = maximum
    @Synchronized fun budget(visible: Int) {
        val next = if (visible > 0) maximum/visible else 0L
        if (closed || bytes == next) return
        bytes = next
        if (visible == 0) windows.clear()
        replan()
    }
    private var used = 0L
    private var closed = false
    private val failed = mutableSetOf<String>()

    init {
        scope.launch {
            for (request in requests) {
                while (isActive) {
                    val (name,edge) = next() ?: break
                    val bitmap = try { decode(name,edge) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { null }
                    catch (_: OutOfMemoryError) { null }
                    ensureActive()
                    if (publish(name,edge,bitmap)) withContext(Dispatchers.Main.immediate) { changed(bitmap == null) }
                }
            }
        }
    }

    @Synchronized private fun next() = wanted.entries.filter { (name,edge) ->
        name !in failed && cache[name]?.edge != edge
    }.minByOrNull { (name,edge) -> edge - (cache[name]?.edge ?: 0) }?.toPair()

    @Synchronized private fun publish(name: String,edge: Int,image: Bitmap?): Boolean {
        if (closed || wanted[name] != edge) return false
        if (image == null || image.allocationByteCount > bytes) return failed.add(name)
        val delta = image.allocationByteCount - (cache[name]?.image?.allocationByteCount ?: 0)
        trim(bytes - delta)
        // Keep the last good resolution until its replacement is ready. A smaller image
        // can always replace its predecessor while a split budget is converging.
        if (delta > 0 && used+delta > bytes) return failed.add(name)
        cache[name] = Entry(edge,image)
        used += delta
        return true
    }

    private fun trim(limit: Long) {
        val iter = cache.entries.iterator()
        while (used > limit && iter.hasNext()) {
            val item = iter.next()
            if (item.key in wanted) continue
            used -= item.value.image.allocationByteCount
            iter.remove()
        }
    }

    @Synchronized fun get(name: String): Bitmap? = cache[name]?.image

    @Synchronized fun plan(owner: Any,sizes: Map<String,Int>) {
        if (closed || bytes == 0L || windows[owner] == sizes) return
        if (sizes.isEmpty()) windows.remove(owner) else windows[owner] = sizes
        replan()
    }

    private fun replan() {
        val combined = mutableMapOf<String,Int>()
        for (window in windows.values) for ((name,edge) in window)
            combined[name] = max(combined[name] ?: 0,edge.coerceIn(1,2048))
        val limit = sqrt(bytes.toDouble()/4/max(1,combined.size)).toInt().coerceIn(1,2048)
        val next = combined.mapValues { (_,size) ->
            min(limit,Integer.highestOneBit(max(127,size-1))*2)
        }
        failed.removeAll { next[it] == null || next[it] != wanted[it] }
        wanted = next
        trim(bytes)
        if (next.isNotEmpty()) requests.trySend(Unit)
    }

    fun release(owner: Any) = plan(owner,emptyMap())

    @Synchronized fun retry() {
        failed.clear()
        requests.trySend(Unit)
    }

    @Synchronized override fun close() {
        closed = true
        requests.close()
        scope.cancel()
        windows.clear()
        cache.clear()
        failed.clear()
        wanted = emptyMap()
        used = 0
    }
}
