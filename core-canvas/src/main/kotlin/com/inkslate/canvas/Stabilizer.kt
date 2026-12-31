package com.inkslate.canvas

import kotlin.math.exp

/** Per-stroke, causal position filter. No prediction, pressure averaging or resampling.
 * Speed and the lag limit are in screen dp so ZoomDock has the same feel as the page. */
class Stabilizer(private val level: Int, private val unit: Float) {
    init { require(level in 0..2 && unit.isFinite() && unit > 0f) }

    private val measured = mutableListOf<StrokePoint>()
    private val filtered = if (level == 0) measured else mutableListOf()
    val raw: List<StrokePoint> get() = measured
    val points: List<StrokePoint> get() = filtered

    fun append(point: StrokePoint): Boolean {
        val last = measured.lastOrNull()
        val p = if (last != null && point.timestampMs < last.timestampMs)
            point.copy(timestampMs=last.timestampMs) else point
        if (last == p) return false
        measured.add(p)
        if (level != 0) filtered.add(if (last == null) p else smooth(p,last))
        return true
    }

    private fun smooth(p: StrokePoint, last: StrokePoint): StrokePoint {
        // Ignore clock quantization in batched packets. Fade out damping by 1.5 dp/ms.
        val ms = (p.timestampMs-last.timestampMs).coerceIn(5L,50L).toFloat()
        val speed = (p.pos-last.pos).length() / (unit*ms*1.5f)
        if (speed >= 1f) return p
        val offset = filtered.last().pos-p.pos
        val length = offset.length()
        if (length == 0f) return p
        val tau = if (level == 1) 11f else 23f
        val lag = (if (level == 1) 1.6f else 3.2f)*unit
        val keep = exp(-ms/tau)*(1f-speed*speed)
        return p.at(p.pos+offset*(keep.coerceAtMost(lag/length)))
    }

    /** The last measured tip owns the endpoint, even on stop with no final UP packet. */
    fun finish(): List<StrokePoint> {
        if (filtered.isNotEmpty()) filtered[filtered.lastIndex] = measured.last()
        return filtered.toList()
    }
}
