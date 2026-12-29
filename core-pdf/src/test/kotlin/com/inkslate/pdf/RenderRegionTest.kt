package com.inkslate.pdf

import android.graphics.Bitmap
import android.graphics.Rect
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RenderRegionTest {
    @Test fun pageMatrixMapsZoomedLastCornerIntoExactPartialBitmapClip() {
        val tile = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
        val area = renderArea(tile, 600, 800, 7200, 9600, 7168, 9216)
        assertEquals(Rect(0, 0, 32, 384), area.clip)
        val corners = floatArrayOf(0f, 0f, 600f, 800f)
        area.matrix.mapPoints(corners)
        assertArrayEquals(floatArrayOf(-7168f, -9216f, 32f, 384f), corners, .001f)
        assertTrue(area.matrix.isAffine)
    }

    @Test fun invalidCropOrRecycledBufferDoesNotEnterNativeRender() {
        val tile = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
        assertThrows(IllegalArgumentException::class.java) { renderArea(tile, 0, 800, 800, 900, 0, 0) }
        assertThrows(IllegalArgumentException::class.java) { renderArea(tile, 600, 800, 800, 900, 800, 0) }
        assertThrows(IllegalArgumentException::class.java) { renderArea(tile, 600, 800, 800, 900, 0, -1) }
        assertThrows(IllegalArgumentException::class.java) { renderArea(tile, 600, 800, Int.MAX_VALUE, 900, 0, 0) }
        tile.recycle()
        assertThrows(IllegalArgumentException::class.java) { renderArea(tile, 600, 800, 800, 900, 0, 0) }
    }
}
