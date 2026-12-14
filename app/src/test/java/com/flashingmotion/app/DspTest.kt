package com.flashingmotion.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

class DspTest {
    private val scene = Random(1).let { r -> IntArray(200 * 200) { r.nextInt(256) } }

    private fun view(ox: Int, oy: Int) = Gray(80, 60, IntArray(80 * 60) { scene[(it / 80 + oy) * 200 + it % 80 + ox] })

    @Test
    fun shiftFollowsContent() {
        // Moving the camera window left/up moves the content right/down.
        assertEquals(3 to 2, frameShift(view(50, 50), view(47, 48), 6))
    }

    @Test
    fun trackerFollowsPoint() {
        val tracker = Tracker(view(50, 50), 40, 30)
        assertEquals(45 to 33, tracker.next(view(45, 47)))
        assertEquals(50 to 36, tracker.next(view(40, 44)))
    }

    private fun rms(a: FloatArray, from: Int, to: Int) = sqrt((from until to).sumOf { (a[it] * a[it]).toDouble() } / (to - from))

    @Test
    fun denoiseRemovesHissAndKeepsTone() {
        val r = Random(2)
        val rate = 16000
        val audio = FloatArray(rate * 2) {
            val hiss = (r.nextFloat() - 0.5f) * 0.05f
            hiss + if (it > rate) (sin(2 * PI * 440 * it / rate) * 0.5).toFloat() else 0f
        }
        val clean = denoise(audio)
        assertTrue(rms(clean, 2000, rate - 2000) < rms(audio, 2000, rate - 2000) * 0.4)
        assertTrue(abs(rms(clean, rate + 2000, rate * 2 - 2000) - rms(audio, rate + 2000, rate * 2 - 2000)) < 0.06)
    }

    @Test
    fun speechIsSplitOnPauses() {
        val rate = 8000
        val audio = FloatArray(rate * 5) {
            val t = it.toFloat() / rate
            if (t in 1f..2f || t in 3f..4f) (sin(2 * PI * 300 * t) * 0.4).toFloat() else 0f
        }
        val parts = speechSegments(audio, rate)
        assertEquals(2, parts.size)
        assertTrue(abs(parts[0].first - 900) < 80)
        assertTrue(abs(parts[1].last - 4200) < 80)
    }

    @Test
    fun beatsFoundOnLoudnessJumps() {
        val energies = List(500) { if (it % 25 in 0..2) 0.5f else 0.02f }
        val beats = beatsFrom(energies)
        assertTrue(beats.size >= 18)
        assertTrue(beats.zipWithNext().all { (a, b) -> b - a == 500L })
    }
}
