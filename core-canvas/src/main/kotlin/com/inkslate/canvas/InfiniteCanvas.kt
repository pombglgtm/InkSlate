package com.inkslate.canvas

import kotlin.math.*

fun PageScene.contentBounds(): Bounds? {
    var region: Bounds? = null
    for (item in elements) {
        if (item is StrokeElement && item.brushType == BrushType.LASER) continue
        val b = item.bounds
        region = region?.let { Bounds(min(b.l,it.l),min(b.t,it.t),max(b.r,it.r),max(b.b,it.b)) } ?: b
    }
    return region
}

data class WorldGrid(val spacing: Float, val columns: IntRange, val rows: IntRange)

object InfiniteCanvas {
    private const val DAILY_MIN = .15f
    fun home(window: Vec2) = ViewportTransform(1f,window*.5f)

    fun fit(window: Vec2, scene: PageScene): ViewportTransform {
        val b = scene.contentBounds() ?: return home(window)
        val scale = min((window.x-48f).coerceAtLeast(1f)/max(1f,b.width),
            (window.y-48f).coerceAtLeast(1f)/max(1f,b.height)).coerceIn(1e-8f,12f)
        return ViewportTransform(scale,window*.5f-b.center*scale,extended=true)
    }

    /** An explicit overview may be below the normal pinch limit. Leave it smoothly. */
    fun navigate(old: ViewportTransform, pivot: Vec2, pan: Vec2, factor: Float): ViewportTransform {
        val scale = (old.scale*factor).coerceIn(min(old.scale, DAILY_MIN),12f)
        val next = pivot+pan-old.world(pivot)*scale
        val limit = 8_000_000f*scale
        fun axis(offset: Float,focus: Float) = offset.coerceIn(-limit,limit+max(0f,focus)*2)
        return ViewportTransform(scale,Vec2(axis(next.x,pivot.x),axis(next.y,pivot.y)),extended=true)
    }

    /** Screen-bounded work, including when fitting a hundred-thousand-unit board. */
    fun grid(tr: ViewportTransform, window: Vec2): WorldGrid {
        var spacing = 32f
        while (spacing*tr.scale < max(14f,max(window.x,window.y)/192)) spacing *= 2
        val origin = tr.world(Vec2(0f,0f))
        val end = tr.world(window)
        fun span(a: Float,b: Float) = floor(a/spacing).toInt()..ceil(b/spacing).toInt()
        return WorldGrid(spacing,span(origin.x,end.x),span(origin.y,end.y))
    }

    /** Translate the actual world extent, including its negative side, before allocating a sheet. */
    fun export(scene: PageScene): PageScene? {
        val b = scene.contentBounds() ?: return null
        val padded = b.expand(max(24f,max(b.width,b.height)*.02f))
        val scale = min(1f,14400f/max(padded.width,padded.height))
        val origin = Vec2(padded.l,padded.t)
        return PageScene(scene.pageId,padded.width*scale,padded.height*scale,
            scene.renderList().map { item ->
                if (item is TapeElement) {
                    // A subpixel dimension can round away while fitting a very wide board.
                    // Keep one representable step on the exported sheet only, never in the edit.
                    val left = (item.x-origin.x)*scale
                    val top = (item.y-origin.y)*scale
                    val right = max(left.nextUp(),(item.frame.r-origin.x)*scale)
                    val bottom = max(top.nextUp(),(item.frame.b-origin.y)*scale)
                    item.copy(frame=Bounds(left,top,right,bottom))
                } else checkNotNull(item.moved(origin,origin*(-1f),scale,0f,null,false))
            })
    }
}
