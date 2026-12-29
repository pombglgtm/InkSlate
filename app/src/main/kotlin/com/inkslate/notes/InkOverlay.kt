package com.inkslate.notes

import android.graphics.*
import android.os.SystemClock
import com.inkslate.canvas.*
import kotlin.math.*

/** UI-thread-only presentation. No page, history, writer or export references. */
internal class LaserTrails {
    private class Trail(val page: String,val pen: Preset) {
        val path = Path()
        var last = SystemClock.uptimeMillis()
        var count = 0
    }

    private val trails = ArrayDeque<Trail>()
    private var current: Trail? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    fun begin(pageId: String,preset: Preset) {
        if (trails.size >= 32) trails.removeFirst()
        current = Trail(pageId,preset).also(trails::addLast)
    }

    fun add(p: Vec2) {
        val active = current ?: return
        if (active.count++ == 0) active.path.moveTo(p.x,p.y)
        active.path.lineTo(p.x,p.y)
        active.last = SystemClock.uptimeMillis()
    }

    fun finish(cancel: Boolean) {
        if (cancel) current?.let(trails::remove)
        current = null
    }

    fun clear() { trails.clear(); current = null }

    fun draw(canvas: Canvas,frame: Frame,density: Float): Boolean {
        val now = SystemClock.uptimeMillis()
        while (trails.isNotEmpty() && trails.first() !== current && now-trails.first().last >= 2400L)
            trails.removeFirst()
        for (line in trails) {
            val sheet = frame.sheets.firstOrNull { it.pane?.pageId == line.page } ?: continue
            val tr = sheet.transform
            val t = if (line === current) 0f else ((now-line.last)/2400f).coerceIn(0f,1f)
            val opacity = 1f-t*t*(3f-2f*t)
            val saved = canvas.save()
            try {
                canvas.translate(tr.offset.x,tr.offset.y)
                canvas.scale(tr.scale,tr.scale)
                if (!sheet.infinite) canvas.clipRect(0f,0f,sheet.width,sheet.height)
                val width = max(line.pen.width,3*density/tr.scale)
                fun layer(factor: Float,color: Int,alpha: Int) {
                    paint.color = color
                    paint.alpha = (alpha*opacity).roundToInt()
                    paint.strokeWidth = width*factor
                    canvas.drawPath(line.path,paint)
                }
                layer(4f,line.pen.color,40)
                layer(2.2f,line.pen.color,100)
                layer(1f,line.pen.color,255)
                layer(.35f,Color.WHITE,220)
            } finally { canvas.restoreToCount(saved) }
        }
        return trails.size > (if (current == null) 0 else 1)
    }
}

internal class BoardPosition(private val density: Float) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = density*12 }
    private var last: ViewportTransform? = null
    private var window: Vec2? = null
    private var label = ""
    private var right = 0f
    private val x = 12f*density

    fun update(tr: ViewportTransform,size: Vec2) {
        if (tr == last && window == size) return
        last = tr
        window = size
        val p = tr.world(size*.5f)
        label = "%.2f%%   x %.0f   y %.0f".format(tr.scale*100,p.x,p.y)
        right = x+paint.measureText(label)+18*density
    }

    fun draw(canvas: Canvas) {
        val size = window ?: return
        val y = size.y-x
        paint.color = 0xb0222934.toInt()
        canvas.drawRoundRect(x,y-26*density,right,y,x,x,paint)
        paint.color = Color.WHITE
        canvas.drawText(label,x+9*density,y-8*density,paint)
    }
}
