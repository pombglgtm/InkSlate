package com.inkslate.canvas

import kotlin.math.abs
import kotlin.test.*

class StabilizerTest {
    @Test fun slowJitterDropsAtEachLevelWithoutChangingPressureTiltTimeOrRawSamples() {
        for (unit in listOf(.2f,1f,3f)) {
            val raw = List(96) { i ->
                StrokePoint(i*unit,(if (i%2==0) unit else -unit),.05f+i*.009f,i*.004f,-i*.003f,i*8L)
            }
            val error = (0..2).map { level ->
                val filter = Stabilizer(level,unit)
                raw.forEach { filter.append(it) }
                assertEquals(raw,filter.raw)
                if (level==0) assertEquals(raw,filter.points)
                val live = filter.points.toList()
                val saved = filter.finish()
                assertEquals(raw.first(),saved.first())
                assertEquals(raw.last(),saved.last())
                assertEquals(live.dropLast(1),saved.dropLast(1))
                assertEquals(raw,saved.mapIndexed { i,p -> p.at(raw[i].pos) })
                assertEquals(raw.map { Brush.width(BrushType.FOUNTAIN_PEN,7f,it) },
                    saved.map { Brush.width(BrushType.FOUNTAIN_PEN,7f,it) })
                live.drop(8).map { abs(it.y)/unit }.average()
            }
            println("Stabilizer unit=$unit mean absolute jitter dp=$error")
            assertTrue(error[2] < error[1] && error[1] < error[0])
            assertTrue(error[1] < .55 && error[2] < .3)
        }
    }

    @Test fun fastMotionTracksExactlyAndLatePacketsKeepTheirPressureAndMonotoneTime() {
        for (level in 0..2) {
            val filter = Stabilizer(level,1f)
            val fast = List(40) { i -> StrokePoint(18f*i,15f*i,.35f,.1f,0f,i*8L) }
            fast.forEach { filter.append(it) }
            assertEquals(fast,filter.points)
            filter.append(fast.last().copy(x=703f,pressure=.15f,timestampMs=300))
            val tail = filter.finish()
            assertEquals(fast.last().copy(x=703f,pressure=.15f),tail.last())
            assertTrue(tail.zipWithNext().all { (a,b) -> a.timestampMs<=b.timestampMs })
        }
    }
}
