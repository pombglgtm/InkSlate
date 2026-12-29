package com.inkslate.canvas

/** A second viewport over the active pane. Positions and the line origin stay in world units. */
data class ZoomBox(val center: Vec2, val factor: Float = 3f, val marginX: Float = center.x) {
    init { require(factor in 2.5f..4f) }

    fun transform(main: ViewportTransform, size: Vec2): ViewportTransform {
        val scale = main.scale*factor
        return ViewportTransform(scale,size*.5f-center*scale,extended=true)
    }
    fun target(main: ViewportTransform, size: Vec2): Bounds {
        val c = main.screen(center)
        val d = size*(.5f/factor)
        return Bounds(c.x-d.x,c.y-d.y,c.x+d.x,c.y+d.y)
    }
    fun moveBy(screenDelta: Vec2, main: ViewportTransform) =
        ZoomBox(center+screenDelta*(1f/main.scale),factor)
    fun resized(value: Float) = copy(factor=value.coerceIn(2.5f,4f))
    fun step(direction: Int, main: ViewportTransform, size: Vec2): ZoomBox {
        val unit = 1f/(factor*main.scale)
        val next = if (direction == 0) Vec2(marginX,center.y+size.y*.8f*unit)
            else center+Vec2(size.x*direction*.8f*unit,0f)
        return copy(center=next)
    }
    fun constrain(paper: Vec2, main: ViewportTransform, size: Vec2): ZoomBox {
        val d = size*(.5f/(factor*main.scale))
        fun clamp(n: Float, half: Float,limit: Float) =
            if (half*2 >= limit) limit/2 else n.coerceIn(half,limit-half)
        return copy(center=Vec2(clamp(center.x,d.x,paper.x),clamp(center.y,d.y,paper.y)),
            marginX=clamp(marginX,d.x,paper.x))
    }
}
