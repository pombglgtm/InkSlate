package com.inkslate.pdf

import android.graphics.*
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.inkslate.canvas.Vec2
import java.io.Closeable
import java.io.File
import kotlinx.coroutines.*
import kotlin.math.*

/** Crop in renderer coordinates without allocating a bitmap for the entire page. */
fun capturePdf(file: File,index: Int,region: com.inkslate.canvas.Bounds): Bitmap {
    require(region.l >= 0 && region.t >= 0 && region.r <= 1 && region.b <= 1 && region.l < region.r && region.t < region.b)
    return openRenderer(file).use { renderer ->
        require(index in 0 until renderer.pageCount)
        renderer.openPage(index).use { page ->
            val w = page.width*(region.r-region.l)
            val h = page.height*(region.b-region.t)
            val scale = min(2048f/max(w,h),12f)
            val bitmap = Bitmap.createBitmap(max(1,(w*scale).roundToInt()),max(1,(h*scale).roundToInt()),Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.WHITE)
            page.render(bitmap,Rect(0,0,bitmap.width,bitmap.height),Matrix().apply {
                setScale(scale,scale)
                postTranslate(-page.width*region.l*scale,-page.height*region.t*scale)
            },PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            bitmap
        }
    }
}

internal fun openRenderer(file: File): PdfRenderer {
    val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    try {
        return PdfRenderer(fd) // Renderer takes ownership on success.
    } catch (e: Throwable) {
        fd.close()
        throw e
    }
}

internal data class RenderArea(val clip: Rect, val matrix: Matrix)

internal fun renderArea(bitmap: Bitmap, width: Int, height: Int, w: Int, h: Int, x: Int, y: Int): RenderArea {
    require(w in 1..MAX_RENDER_SIDE && h in 1..MAX_RENDER_SIDE && x in 0 until w && y in 0 until h)
    require(!bitmap.isRecycled && bitmap.isMutable && bitmap.config == Bitmap.Config.ARGB_8888)
    require(bitmap.width in 1..MAX_PREVIEW_SIDE && bitmap.height in 1..MAX_PREVIEW_SIDE)
    require(width > 0 && height > 0)
    val sx = w.toFloat() / width
    val sy = h.toFloat() / height
    require(sx.isFinite() && sy.isFinite() && sx > 0f && sy > 0f)
    val clip = Rect(0, 0, min(bitmap.width, w - x), min(bitmap.height, h - y))
    val transform = Matrix().apply {
        setScale(sx, sy)
        postTranslate(-x.toFloat(), -y.toFloat())
    }
    return RenderArea(clip, transform)
}

internal fun PdfRenderer.Page.renderRegion(bitmap: Bitmap, w: Int, h: Int, x: Int = 0, y: Int = 0) {
    val area = renderArea(bitmap, width, height, w, h, x, y)
    bitmap.eraseColor(Color.WHITE)
    render(bitmap, area.clip, area.matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
}

/** Identity only. No references to a View, Activity or its lifecycle. */
class PdfWindow(val dock: Boolean = false)

class PdfWindowPlan internal constructor(
    val visible: List<PdfTileKey>, val overscan: List<PdfTileKey>,
    val prefetch: List<PdfTileKey>, val generation: Long
)

private class WindowState(
    val width: Int, val height: Int, val budget: Long, val views: List<PdfViewport>,
    val direction: Vec2, val layout: TileLayout, val nearby: List<PdfTileKey>
)

typealias PdfImage = Pair<PdfTileKey, Bitmap>

/** References for one draw only. Never attach these to a retained Frame. */
class PdfLayers internal constructor(
    val base: PdfImage?, val previous: List<PdfImage>, val target: List<PdfImage>
)

/** One renderer, queue and cache set per open document. The UI never waits for PDFium. */
class PdfTiles(private val file: File, val memory: PdfMemory) : Closeable {
    private val queue = PdfRenderQueue()
    private var renderer: PdfRenderer? = null
    @Volatile private var closed = false
    private var quality = PdfQuality.HIGH
    private var generation = 0L
    private var pressure = 0
    private val single = PdfWindow()
    private val windows = mutableMapOf<PdfWindow, WindowState>()
    private var paired = false
    private var reserveDock = false
    // Up to five visible sheets per camera and an extra anchor in the magnifier.
    // Reserve these slots before either pane submits, independent of arrival order.
    private val slots get() = if (paired) max(11,memory.previewSlots) else memory.previewSlots

    @Synchronized fun partition(twoPanes: Boolean,dock: Boolean): Boolean {
        if (closed || paired == twoPanes && reserveDock == dock) return false
        paired = twoPanes
        reserveDock = dock
        resetWindows()
        return true
    }
    private var ringWanted: Set<PdfTileKey> = emptySet()
    private var prefetchWanted: Set<PdfTileKey> = emptySet()
    private var wanted: Set<PdfTileKey> = emptySet()
    private fun cache(bytes: Long) = ByteLru<PdfTileKey, Bitmap>(max(1, bytes)) { it.allocationByteCount.toLong() }
    private val previews = cache(memory.previews)
    private val detail = cache(memory.detail)
    private val thumbs = cache(memory.thumbnails)
    private val cleanup = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Synchronized fun isCurrent(epoch: Long) = !closed && generation == epoch

    @Synchronized fun setQuality(value: PdfQuality) {
        if (closed || quality == value) return
        quality = value
        generation++
        pressure = 0
        resetWindows()
        detail.clear()
    }

    /** One standard-density retry, then preview only. Never spin on a failing allocation. */
    @Synchronized fun reduceMemory(): Boolean {
        if (closed || pressure >= 2) return false
        pressure++
        generation++
        resetWindows()
        previews.clear()
        detail.clear()
        thumbs.clear()
        return true
    }

    private fun resetWindows() {
        windows.clear()
        ringWanted = emptySet()
        wanted = emptySet()
        prefetchWanted = emptySet()
    }

    @Synchronized fun release(owner: PdfWindow) {
        if (windows.remove(owner) != null) refreshWants()
    }

    private fun refreshWants() {
        wanted = windows.values.flatMapTo(linkedSetOf()) { it.layout.visible }
        var free = memory.available - wanted.sumOf { if (it.preview) 0L else it.bytes }
        ringWanted = buildSet {
            for (window in windows.values) for (key in window.layout.overscan) {
                if (key !in wanted && key.bytes <= free && add(key)) free -= key.bytes
            }
        }
        val freeSlots = (slots - wanted.count { it.preview }).coerceAtLeast(0)
        prefetchWanted = windows.values.asSequence().flatMap { it.nearby }
            .filterNot { it in wanted }.distinct().take(freeSlots).toSet()
        // Keep active pixels ahead of stale pages, even when a new neighbour arrives.
        wanted.forEach { cache(it).get(it) }
    }

    fun plan(pages: List<PdfViewport>, width: Int, height: Int,
             owner: PdfWindow = single, split: Boolean = false): List<PdfTileKey> =
        request(pages, width, height, owner, split).visible

    /** Resolve offsets against logical document rows, never PDF source-page arithmetic.
     * Only the main view chooses neighbours. Either view can finish the shared plan. */
    @Synchronized fun request(pages: List<PdfViewport>, width: Int, height: Int,
                              owner: PdfWindow = single, split: Boolean = false,
                              neighbour: (Int) -> PlannedPage? = { null }): PdfWindowPlan {
        if (closed) return PdfWindowPlan(emptyList(), emptyList(), emptyList(), generation)
        val share = when {
            paired -> memory.available * (if (owner.dock) 1 else 2) / (if (reserveDock) 5 else 4)
            owner.dock -> memory.available / 3
            split -> memory.available * 2 / 3
            else -> memory.available
        }
        // A dock can attach before its main window has submitted the smaller quota.
        // The joint cap takes precedence, including during that one-frame transition.
        val reserved = windows.filterKeys { it !== owner }.values
            .flatMap { it.layout.visible }.distinct().sumOf { if (it.preview) 0L else it.bytes }
        val budget = min(share, memory.available-reserved)
        val last = windows[owner]
        val movement = pages.firstNotNullOfOrNull { view ->
            val old = last?.views?.find { it.page == view.page }?.transform
            if (old != null && old.scale == view.transform.scale) old.offset-view.transform.offset else null
        }
        val direction = movement?.takeIf { it.length()>0 } ?: last?.direction ?: Vec2(0f,0f)
        // A one-pixel pan may expose a full extra row. After a genuine budget
        // downshift, don't oscillate back up as that row enters and leaves.
        // Changing anchor, scale, surface size or quota starts a fresh decision.
        val ceilings = if (last != null && last.width == width && last.height == height &&
            last.budget == budget && last.views.firstOrNull()?.page == pages.firstOrNull()?.page)
            last.layout.levels.filterKeys { page ->
                val old = last.views.first { it.page == page }
                pages.any { it.page == page && it.transform.scale == old.transform.scale }
            } else emptyMap()
        val layout = memory.layout(pages,width,height,quality,generation,pressure,budget,direction,ceilings,slots)
        val nearby = buildList {
            if (!owner.dock && pressure == 0 && width > 0 && height > 0) {
                val radius = if (memory.previewSlots >= 7) 2 else 1
                for (n in 1..radius) for (offset in listOf(n, -n)) {
                    val row = neighbour(offset) ?: continue
                    val index = row.sourcePdfPageIndex ?: continue
                    memory.preview(index, row.width, row.height, pressure, slots)?.let { add(it) }
                }
            }
        }
        windows[owner] = WindowState(width,height,budget,pages.take(5),direction,layout,nearby)
        refreshWants()
        return PdfWindowPlan(layout.visible, ringWanted.toList(), prefetchWanted.toList(), generation)
    }

    private fun cache(key: PdfTileKey) = if (key.preview) previews else detail
    // A retired draw must not promote off-screen entries ahead of the latest visible set.
    @Synchronized fun peek(key: PdfTileKey) = if (key in wanted) cache(key).get(key) else null

    /** Retired frames may read resident pixels, but must not promote them in the LRU. */
    @Synchronized fun drawable(key: PdfTileKey): PdfImage? {
        if (closed || (!key.preview && key.generation != generation)) return null
        if (key in wanted) cache(key).get(key)?.let { return key to it }
        if (!key.preview) return detail.find { it == key }
        return previews.find { it == key } ?: previews.find { it.page == key.page }
            ?: thumbs.find { it.page == key.page }
    }

    /** Take a coherent snapshot under the cache lock, never hold it while drawing.
     * A complete target skips even the lookup of lower layers. */
    @Synchronized fun layers(keys: List<PdfTileKey>, view: PdfViewport, width: Int, height: Int): PdfLayers {
        val goal = keys.firstOrNull { !it.preview }
        val ready = keys.mapNotNull { if (it.preview) null else drawable(it) }
        if (goal != null && ready.size == keys.count { !it.preview }) return PdfLayers(null, emptyList(), ready)
        val base = keys.firstOrNull { it.preview }?.let(::drawable)
        if (goal == null || !isCurrent(goal.generation)) return PdfLayers(base, emptyList(), ready)
        val coarse = base?.first?.pixels ?: 0L
        // A pinch can move on after a single block of an intermediate level.
        // Resolve the nearest higher, then highest lower level *per uncovered
        // region*. The renderer clips out each better block before using another.
        val previous = detail.matching { tile ->
            tile.page == view.page && tile.generation == generation &&
                tile.pixels > coarse && tile.pixels != goal.pixels &&
                tile.destination(view).let { it.l < width && it.t < height && it.r > 0 && it.b > 0 }
        }.sortedBy { (tile,_) ->
            if (tile.pixels > goal.pixels) tile.pixels else Long.MAX_VALUE-tile.pixels
        }
        return PdfLayers(base,previous,ready)
    }

    /** Called under the page queue's mutex. Keep one page open for a group of visible blocks. */
    private fun openPage(index: Int): PdfRenderer.Page {
        val pdf = renderer ?: openRenderer(file).also { renderer = it }
        require(index < pdf.pageCount)
        return pdf.openPage(index)
    }

    private fun priority(key: PdfTileKey): PdfPriority? = when {
        key in wanted -> if (key.preview) PdfPriority.VISIBLE else PdfPriority.DETAIL
        key in ringWanted || key in prefetchWanted -> PdfPriority.PREFETCH
        else -> null
    }

    /** Called under the page mutex. Check membership immediately before allocation
     * and again after PDFium returns: cancellation does not interrupt a native draw. */
    private suspend fun render(page: PdfRenderer.Page, key: PdfTileKey,
                               rank: PdfPriority, epoch: Long): Bitmap? {
        val job = currentCoroutineContext()
        job.ensureActive()
        val target = if (rank == PdfPriority.BACKGROUND) thumbs else cache(key)
        synchronized(this) {
            if (closed || epoch != generation || (target !== thumbs && priority(key) != rank)) return null
            target.get(key)?.let { return it }
        }
        require(key.bytes <= memory.inFlight)
        val image = Bitmap.createBitmap(key.width, key.height, Bitmap.Config.ARGB_8888).also { bitmap ->
            page.renderRegion(bitmap, key.fullWidth, key.fullHeight, key.x-key.padLeft, key.y-key.padTop)
        }
        synchronized(this) {
            // A ring tile can become central and a neighbour visible during a native call.
            // Publish by live membership, even if the original submission was superseded.
            if (closed || epoch != generation || (target !== thumbs && priority(key) == null)) return null
            // With a full cache the oldest tiles may be the centre of the last
            // sharp level. Evict old rings and already-covered blocks first.
            val stored = when (target) {
                thumbs -> thumbs.put(key,image)
                previews -> previews.put(key,image,wanted)
                else -> detail.put(key,image,wanted) { previous ->
                    wanted.any { goal ->
                        !goal.preview && goal!=key && previous.overlaps(goal) && goal !in detail
                    }
                }
            }
            if (!stored) return null
        }
        return image
    }

    suspend fun load(keys: List<PdfTileKey>, invalidate: () -> Unit) {
        currentCoroutineContext().ensureActive()
        if (keys.isEmpty() || closed) return
        val epoch: Long
        val batches: Map<PdfPriority?, List<PdfTileKey>>
        synchronized(this) {
            epoch = generation
            batches = keys.groupBy(::priority)
        }
        for (rank in PdfPriority.entries) {
            val work = batches[rank] ?: continue
            currentCoroutineContext().ensureActive()
            if (work.all { cachedAt(it, rank, epoch) }) {
                if (rank != PdfPriority.PREFETCH) invalidate()
                continue
            }
            queue.batch(rank) {
                withContext(Dispatchers.IO) {
                    // Keep centre-first order across page seams, opening each contiguous run once.
                    var i = 0
                    while (i < work.size) {
                        val page = work[i].page
                        val start = i++
                        while (i < work.size && work[i].page == page) i++
                        loadPage(page, work.subList(start, i), rank, epoch, invalidate)
                    }
                }
            }
        }
    }

    @Synchronized private fun cachedAt(key: PdfTileKey, rank: PdfPriority, epoch: Long) =
        isCurrent(epoch) && priority(key) == rank && cache(key).get(key) != null

    @Synchronized private fun missing(keys: List<PdfTileKey>, rank: PdfPriority, epoch: Long): List<PdfTileKey> {
        if (!isCurrent(epoch)) return emptyList()
        // Either window can finish the shared ring and read-ahead list.
        if (rank == PdfPriority.PREFETCH && wanted.any { cache(it).get(it) == null }) return emptyList()
        return keys.filter { priority(it) == rank && cache(it).get(it) == null }
    }

    private suspend fun loadPage(index: Int, keys: List<PdfTileKey>, rank: PdfPriority,
                                 epoch: Long, invalidate: () -> Unit) {
        var pending = keys
        while (pending.isNotEmpty()) {
            pending = queue.page(rank) {
                val work = missing(pending, rank, epoch)
                if (work.isEmpty()) {
                    // Another window may have completed this page while we waited.
                    if (rank != PdfPriority.PREFETCH && pending.any { cachedAt(it, rank, epoch) }) invalidate()
                    return@page emptyList()
                }
                openPage(index).use { page ->
                    for ((i, key) in work.withIndex()) {
                        // Close the page and release the mutex before yielding between blocks.
                        if (queue.hasHigher(rank)) return@page work.drop(i)
                        if (render(page, key, rank, epoch) != null) {
                            // No suspension or cancellation check between insertion and notification.
                            invalidate()
                        }
                    }
                }
                emptyList()
            }
        }
    }

    /** PDFBox has its own document; wait between pages without holding PDFium's mutex. */
    suspend fun awaitBackground() {
        queue.awaitTurn(PdfPriority.BACKGROUND)
        if (closed) throw CancellationException("PDF closed")
    }

    suspend fun thumbnail(index: Int, width: Int, height: Int): Bitmap {
        require(width in 1..320 && height in 1..320)
        val key = PdfTileKey(index, width, height, 0, 0, true)
        return withContext(Dispatchers.IO) {
            queue.page(PdfPriority.BACKGROUND) {
                val epoch = synchronized(this@PdfTiles) { check(!closed); generation }
                thumbs.get(key) ?: openPage(index).use {
                    val result = render(it, key, PdfPriority.BACKGROUND, epoch)
                    currentCoroutineContext().ensureActive()
                    result ?: throw CancellationException("Thumbnail retired")
                }
            }
        }
    }

    // Never recycle an evicted image. A submitted hardware frame may still reference it.
    @Synchronized override fun close() {
        if (closed) return
        closed = true
        resetWindows()
        previews.clear()
        detail.clear()
        thumbs.clear()
        cleanup.launch {
            try {
                queue.page(PdfPriority.VISIBLE) {
                    renderer?.close()
                    renderer = null
                }
            } finally { cleanup.cancel() }
        }
    }

    companion object {
        suspend fun validate(file: File, count: Int) {
            openRenderer(file).use { pdf ->
                require(pdf.pageCount == count)
                for (index in 0 until count) {
                    currentCoroutineContext().ensureActive()
                    pdf.openPage(index).use { require(it.width > 0 && it.height > 0) }
                }
            }
        }
    }
}
