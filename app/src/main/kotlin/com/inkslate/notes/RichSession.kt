package com.inkslate.notes

import android.graphics.Bitmap
import androidx.compose.runtime.*
import com.inkslate.canvas.*
import com.inkslate.storage.ImageAssets
import java.io.Closeable
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlin.math.*

internal data class TextDraft(val pageId: String,val element: TextElement,val original: TextElement?)
internal enum class CropMode { RECTANGLE, FREEHAND }
internal enum class BoardView { HOME, CONTENT }

/** Only the open document owns the clipboard, draft and image requests. */
internal class RichSession(val assets: ImageAssets,onImages: (Boolean) -> Unit) : Closeable {
    val images = SceneImages(assets,onImages)
    val zoom = ZoomSession()
    val laser = LaserTrails()
    var clipboard by mutableStateOf<PaneSelection?>(null)
    var capturing by mutableStateOf(false)
    var highlight: Pair<String,Bounds>? = null
    var placingText by mutableStateOf(false)
    var draft by mutableStateOf<TextDraft?>(null)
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
        capturing = false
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
        images.close()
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
internal class SceneImages(private val files: ImageAssets,private val changed: (failed: Boolean) -> Unit) : Closeable {
    private data class Entry(val edge: Int,val image: Bitmap)
    private val scope = CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val requests = Channel<Unit>(Channel.CONFLATED)
    private val windows = mutableMapOf<Any,Map<String,Int>>()
    private var wanted = emptyMap<String,Int>()
    private val cache = LinkedHashMap<String,Entry>(16,.75f,true)
    private val maximum = min(32L*1024*1024,Runtime.getRuntime().maxMemory()/12)
    private var bytes = maximum
    @Synchronized fun budget(visible: Int) {
        bytes = maximum/visible.coerceAtLeast(1)
        cache.clear()
        windows.clear()
        wanted = emptyMap()
        failed.clear()
        used = 0
    }
    private var used = 0L
    private var closed = false
    private val failed = mutableSetOf<String>()

    init {
        scope.launch {
            for (request in requests) {
                while (isActive) {
                    val (name,edge) = next() ?: break
                    val bitmap = try { files.read(name,edge) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { null }
                    catch (_: OutOfMemoryError) { null }
                    ensureActive()
                    if (publish(name,edge,bitmap)) withContext(Dispatchers.Main.immediate) { changed(bitmap == null) }
                }
            }
        }
    }

    @Synchronized private fun next() = wanted.entries.firstOrNull { (name,edge) ->
        name !in failed && cache[name]?.edge != edge
    }?.toPair()

    @Synchronized private fun publish(name: String,edge: Int,image: Bitmap?): Boolean {
        if (closed || wanted[name] != edge) return false
        if (image == null || image.allocationByteCount > bytes) return failed.add(name)
        cache.remove(name)?.let { used -= it.image.allocationByteCount }
        val iter = cache.entries.iterator()
        while (used+image.allocationByteCount > bytes && iter.hasNext()) {
            val item = iter.next()
            if (item.key in wanted && item.value.edge == wanted[item.key]) continue
            used -= item.value.image.allocationByteCount
            iter.remove()
        }
        if (used+image.allocationByteCount > bytes) return failed.add(name)
        cache[name] = Entry(edge,image)
        used += image.allocationByteCount
        return true
    }

    @Synchronized fun get(name: String): Bitmap? = cache[name]?.image

    @Synchronized fun plan(owner: Any,sizes: Map<String,Int>) {
        if (closed || windows[owner] == sizes) return
        if (sizes.isEmpty()) windows.remove(owner) else windows[owner] = sizes
        val combined = mutableMapOf<String,Int>()
        for (window in windows.values) for ((name,edge) in window)
            combined[name] = max(combined[name] ?: 0,edge.coerceIn(1,2048))
        val limit = sqrt(bytes.toDouble()/4/max(1,combined.size)).toInt().coerceIn(1,2048)
        val next = combined.mapValues { (_,size) ->
            min(limit,Integer.highestOneBit(max(127,size-1))*2)
        }
        if (next == wanted) return
        failed.retainAll(next.keys)
        wanted = next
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
