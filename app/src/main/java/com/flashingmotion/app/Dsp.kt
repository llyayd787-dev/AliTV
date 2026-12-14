package com.flashingmotion.app

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/* Pure computations with no Android types, so they are unit tested on the build server. */

/** A small grayscale picture. */
class Gray(val width: Int, val height: Int, val data: IntArray) {
    operator fun get(x: Int, y: Int) = data[y * width + x]
}

/** How far the content moved from [prev] to [cur], in pixels, searching up to [range] each way. */
fun frameShift(prev: Gray, cur: Gray, range: Int): Pair<Int, Int> {
    var best = Long.MAX_VALUE
    var bx = 0
    var by = 0
    for (dy in -range..range) for (dx in -range..range) {
        var sum = 0L
        var y = range
        while (y < cur.height - range) {
            var x = range
            while (x < cur.width - range) {
                sum += abs(cur[x, y] - prev[x - dx, y - dy])
                x += 2
            }
            y += 2
        }
        // Prefer the smaller movement when two are equally good.
        val score = sum * 100 + abs(dx) + abs(dy)
        if (score < best) {
            best = score
            bx = dx
            by = dy
        }
    }
    return bx to by
}

fun movingAverage(values: FloatArray, radius: Int): FloatArray = FloatArray(values.size) { i ->
    var sum = 0f
    for (j in i - radius..i + radius) sum += values[j.coerceIn(0, values.lastIndex)]
    sum / (radius * 2 + 1)
}

/** Follows the square of side 2*[half]+1 around a point from frame to frame. */
class Tracker(first: Gray, startX: Int, startY: Int, private val half: Int = 8, private val range: Int = 14) {
    private val side = half * 2 + 1
    var x = startX.coerceIn(half, first.width - half - 1)
        private set
    var y = startY.coerceIn(half, first.height - half - 1)
        private set
    private val template = IntArray(side * side) { first[x - half + it % side, y - half + it / side] }

    fun next(frame: Gray): Pair<Int, Int> {
        var best = Int.MAX_VALUE
        var bx = x
        var by = y
        for (cy in (y - range).coerceAtLeast(half)..(y + range).coerceAtMost(frame.height - half - 1)) {
            for (cx in (x - range).coerceAtLeast(half)..(x + range).coerceAtMost(frame.width - half - 1)) {
                var sum = 0
                for (i in template.indices) sum += abs(frame[cx - half + i % side, cy - half + i / side] - template[i])
                val score = sum * 4 + abs(cx - x) + abs(cy - y)
                if (score < best) {
                    best = score
                    bx = cx
                    by = cy
                }
            }
        }
        // A very poor match means the object is hidden: stay where we were.
        if (best / 4 / template.size < 45) {
            x = bx
            y = by
            for (i in template.indices) template[i] = (template[i] * 7 + frame[x - half + i % side, y - half + i / side]) / 8
        }
        return x to y
    }
}

private fun fft(re: FloatArray, im: FloatArray, inverse: Boolean) {
    val n = re.size
    var j = 0
    for (i in 1 until n) {
        var bit = n shr 1
        while (j and bit != 0) {
            j = j xor bit
            bit = bit shr 1
        }
        j = j or bit
        if (i < j) {
            re[i] = re[j].also { re[j] = re[i] }
            im[i] = im[j].also { im[j] = im[i] }
        }
    }
    var len = 2
    while (len <= n) {
        val angle = 2 * PI / len * (if (inverse) 1 else -1)
        val wr = cos(angle).toFloat()
        val wi = sin(angle).toFloat()
        for (start in 0 until n step len) {
            var cr = 1f
            var ci = 0f
            for (k in 0 until len / 2) {
                val a = start + k
                val b = a + len / 2
                val tr = re[b] * cr - im[b] * ci
                val ti = re[b] * ci + im[b] * cr
                re[b] = re[a] - tr
                im[b] = im[a] - ti
                re[a] += tr
                im[a] += ti
                val next = cr * wr - ci * wi
                ci = cr * wi + ci * wr
                cr = next
            }
        }
        len = len shl 1
    }
    if (inverse) for (i in 0 until n) {
        re[i] /= n
        im[i] /= n
    }
}

/**
 * Removes steady background noise (fan, hiss, hum) by spectral subtraction.
 * The noise is learnt from the quietest tenth of the recording.
 */
fun denoise(samples: FloatArray, strength: Float = 2f): FloatArray {
    val n = 1024
    val hop = n / 4
    if (samples.size < n) return samples.copyOf()
    val window = FloatArray(n) { (0.5 - 0.5 * cos(2 * PI * it / n)).toFloat() }
    val starts = (-n + hop until samples.size step hop).toList()

    fun spectrum(start: Int, re: FloatArray, im: FloatArray) {
        for (i in 0 until n) {
            val at = start + i
            re[i] = if (at >= 0 && at < samples.size) samples[at] * window[i] else 0f
            im[i] = 0f
        }
        fft(re, im, false)
    }

    val re = FloatArray(n)
    val im = FloatArray(n)
    val inside = starts.filter { it >= 0 && it + n <= samples.size }
    val quiet = inside.sortedBy { start ->
        var e = 0f
        for (i in start until start + n) e += samples[i] * samples[i]
        e
    }.take((inside.size / 10).coerceAtLeast(1))
    val noise = FloatArray(n)
    for (start in quiet) {
        spectrum(start, re, im)
        for (i in 0 until n) noise[i] += sqrt(re[i] * re[i] + im[i] * im[i]) / quiet.size
    }

    val out = FloatArray(samples.size)
    val previous = FloatArray(n) { 1f }
    for (start in starts) {
        spectrum(start, re, im)
        for (i in 0 until n) {
            val magnitude = sqrt(re[i] * re[i] + im[i] * im[i])
            val wanted = if (magnitude <= 0f) 0f else ((magnitude - strength * noise[i]) / magnitude).coerceAtLeast(0.08f)
            // Smoothing over time avoids "musical" artefacts.
            val gain = maxOf(wanted, previous[i] * 0.6f)
            previous[i] = gain
            re[i] *= gain
            im[i] *= gain
        }
        fft(re, im, true)
        for (i in 0 until n) {
            val at = start + i
            if (at >= 0 && at < samples.size) out[at] += re[i] * window[i] / 1.5f
        }
    }
    return out
}

/** Stretches of speech, in milliseconds, separated by pauses and never longer than [maxMs]. */
fun speechSegments(samples: FloatArray, rate: Int, maxMs: Long = 6000): List<LongRange> {
    val window = rate / 50
    if (window == 0 || samples.size < window) return emptyList()
    val levels = FloatArray(samples.size / window) { w ->
        var sum = 0f
        for (i in w * window until (w + 1) * window) sum += samples[i] * samples[i]
        sqrt(sum / window)
    }
    val sorted = levels.sortedArray()
    val floor = sorted[sorted.size / 10]
    val peak = sorted[sorted.size * 95 / 100]
    if (peak < 0.01f) return emptyList()
    val threshold = floor + (peak - floor) * 0.12f

    val result = ArrayList<LongRange>()
    var from = -1
    var lastLoud = -1
    fun close() {
        if (from >= 0 && lastLoud - from >= 12) {
            result.add((from * 20L - 100).coerceAtLeast(0)..(lastLoud * 20L + 200).coerceAtMost(levels.size * 20L))
        }
        from = -1
    }
    for (i in levels.indices) {
        if (levels[i] > threshold) {
            if (from < 0) from = i
            lastLoud = i
            if ((i - from) * 20L >= maxMs) close()
        } else if (from >= 0 && i - lastLoud > 17) close()
    }
    close()
    return result
}
