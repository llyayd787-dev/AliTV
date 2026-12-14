package com.flashingmotion.app

import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/* Everything that changes over time lives here, so the preview and the export always agree. */

data class Frame(
    val scale: Float = 1f,
    val x: Float = 0f,
    val y: Float = 0f,
    val rotation: Float = 0f,
    val white: Float = 0f,
    val black: Float = 0f,
    /** Progress 0..1 of a transition that still shows the previous picture, or -1. */
    val progress: Float = -1f
)

fun keyframeAt(keys: List<Keyframe>, at: Long): Keyframe {
    if (keys.isEmpty()) return Keyframe(at)
    val next = keys.indexOfFirst { it.at >= at }
    if (next == 0) return keys.first()
    if (next < 0) return keys.last()
    val a = keys[next - 1]
    val b = keys[next]
    val raw = (at - a.at).toFloat() / (b.at - a.at).coerceAtLeast(1)
    val t = raw * raw * (3 - 2 * raw)
    fun mix(from: Float, to: Float) = from + (to - from) * t
    return Keyframe(at, mix(a.scale, b.scale), mix(a.x, b.x), mix(a.y, b.y), mix(a.rotation, b.rotation))
}

/** Length of the transition into clip [index], never longer than either neighbour. */
private fun Project.transitionLength(index: Int): Long =
    minOf(clips[index].transitionMs, clips[index].durationMs, clips[index - 1].durationMs)

fun frameAt(project: Project, ms: Long): Frame {
    if (project.clips.isEmpty()) return Frame()
    val i = project.indexAt(ms)
    val clip = project.clips[i]
    val start = project.startOf(i)
    val local = (ms - start).coerceAtLeast(0)
    val key = keyframeAt(clip.keyframes, clip.startMs + (local * clip.speed).toLong())
    var scale = key.scale
    var x = key.x
    var y = key.y
    var rotation = key.rotation
    var white = 0f
    var black = 0f
    var progress = -1f

    when (clip.fx) {
        Fx.NONE -> Unit
        Fx.SHAKE -> {
            scale *= 1.06f
            x += 0.015f * sin(local * 0.09f)
            y += 0.012f * cos(local * 0.13f)
        }
        Fx.PULSE -> {
            val left = 1f - (local % 500) / 500f
            scale *= 1f + 0.09f * left * left * left
        }
        Fx.GLITCH -> if (local % 700 < 160) {
            val step = local / 40
            scale *= 1.08f
            x += if (step % 2 == 0L) 0.035f else -0.03f
            if (step % 3 == 0L) white = 0.12f
        }
        Fx.KENBURNS -> scale *= 1f + 0.18f * (local.toFloat() / clip.durationMs).coerceIn(0f, 1f)
    }

    /** [near] is 1 right at the cut and falls to 0 away from it. */
    fun apply(transition: Transition, near: Float, incoming: Boolean) {
        val ease = near * near
        when (transition) {
            Transition.ZOOM -> scale *= 1f + 0.4f * ease
            Transition.ZOOM_BIG -> scale *= 1f + 2.2f * near * near * near
            Transition.ZOOM_OUT -> scale *= 1f - 0.65f * ease
            Transition.FLASH -> white = maxOf(white, near)
            Transition.FLASH_BIG -> {
                white = maxOf(white, min(1f, near * 1.7f))
                scale *= 1f + 0.5f * ease
            }
            Transition.FADE -> black = maxOf(black, near)
            Transition.SLIDE -> x += if (incoming) ease else -ease
            Transition.SPIN -> {
                rotation += (if (incoming) -90f else 90f) * ease
                scale *= 1f + 0.8f * ease
            }
            Transition.SHAKE -> {
                scale *= 1f + 0.25f * near
                x += 0.06f * near * sin(ms * 0.11f)
                y += 0.04f * near * cos(ms * 0.17f)
                white = maxOf(white, 0.35f * ease * near)
            }
            Transition.GLITCH -> {
                val step = ms / 40
                scale *= 1f + 0.15f * near
                x += (if (step % 2 == 0L) 0.09f else -0.07f) * near
                if (step % 3 == 0L) white = maxOf(white, 0.3f * near)
            }
            else -> Unit
        }
    }

    // Arriving: the second half of a two-sided transition, or all of one that shows the previous picture.
    if (i > 0) {
        val length = project.transitionLength(i)
        if (clip.transition.fromPrevious) {
            if (local < length) {
                val p = local.toFloat() / length
                progress = p * p * (3 - 2 * p)
                if (clip.transition == Transition.PUSH) x += 1f - progress
                if (clip.transition == Transition.UP) y += 1f - progress
            }
        } else if (local < length / 2) apply(clip.transition, 1f - local * 2f / length, true)
    }
    // Leaving: the first half of the next clip's transition.
    val next = project.clips.getOrNull(i + 1)
    if (next != null && !next.transition.fromPrevious) {
        val half = project.transitionLength(i + 1) / 2
        val remaining = (start + clip.durationMs - ms).coerceAtLeast(0)
        if (remaining < half) apply(next.transition, 1f - remaining.toFloat() / half, false)
    }
    return Frame(scale, x, y, rotation, white, black, progress)
}

/** Volume multiplier for fade in / fade out at [ms] inside a span of [totalMs]. */
fun fadeGain(ms: Long, totalMs: Long, fadeInMs: Long, fadeOutMs: Long): Float {
    var gain = 1f
    if (fadeInMs > 0) gain = min(gain, ms.toFloat() / fadeInMs)
    if (fadeOutMs > 0) gain = min(gain, (totalMs - ms).toFloat() / fadeOutMs)
    return gain.coerceIn(0f, 1f)
}
