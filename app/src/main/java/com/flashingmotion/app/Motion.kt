package com.flashingmotion.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.LruCache
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/* Everything that changes over time lives here, so the preview and the export always agree. */

const val TRANSITION_MS = 350L
const val SIGNATURE = "✦ Flashing Motion"

data class Frame(
    val scale: Float = 1f,
    val x: Float = 0f,
    val y: Float = 0f,
    val rotation: Float = 0f,
    val white: Float = 0f,
    val black: Float = 0f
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

fun frameAt(project: Project, ms: Long): Frame {
    if (project.clips.isEmpty()) return Frame()
    val i = project.indexAt(ms)
    val clip = project.clips[i]
    val local = (ms - project.startOf(i)).coerceAtLeast(0)
    val key = keyframeAt(clip.keyframes, clip.startMs + (local * clip.speed).toLong())
    var scale = key.scale
    var x = key.x
    var y = key.y
    var rotation = key.rotation
    var white = 0f
    var black = 0f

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

    if (local < TRANSITION_MS) {
        val left = 1f - local.toFloat() / TRANSITION_MS
        val ease = left * left
        when (clip.transition) {
            Transition.NONE -> Unit
            Transition.FADE -> black = left
            Transition.FLASH -> white = left
            Transition.ZOOM -> scale *= 1f + 0.35f * ease
            Transition.SLIDE -> x += ease
            Transition.SPIN -> {
                rotation += 90f * ease
                scale *= 1f + 0.8f * ease
            }
        }
    }
    // A fade also darkens the end of the clip before it.
    val remaining = project.startOf(i) + clip.durationMs - ms
    if (project.clips.getOrNull(i + 1)?.transition == Transition.FADE && remaining < TRANSITION_MS) {
        black = maxOf(black, 1f - remaining.coerceAtLeast(0).toFloat() / TRANSITION_MS)
    }
    return Frame(scale, x, y, rotation, white, black)
}

/** Volume multiplier for fade in / fade out at [ms] inside a span of [totalMs]. */
fun fadeGain(ms: Long, totalMs: Long, fadeInMs: Long, fadeOutMs: Long): Float {
    var gain = 1f
    if (fadeInMs > 0) gain = min(gain, ms.toFloat() / fadeInMs)
    if (fadeOutMs > 0) gain = min(gain, (totalMs - ms).toFloat() / fadeOutMs)
    return gain.coerceIn(0f, 1f)
}

/** 4x5 colour matrix (offsets in 0..1) for the clip's filter followed by its manual grading. */
fun colorMatrix(clip: Clip): FloatArray {
    val a = clip.adjust
    val s = 1f + a.saturation
    val c = 1f + a.contrast * 0.6f
    val offset = (1f - c) / 2f + a.brightness * 0.35f
    val gains = floatArrayOf(1f + 0.2f * a.temperature, 1f, 1f - 0.2f * a.temperature)
    val luma = floatArrayOf(0.2126f, 0.7152f, 0.0722f)
    val grade = FloatArray(20)
    for (row in 0..2) {
        for (col in 0..2) grade[row * 5 + col] = (luma[col] * (1 - s) + if (row == col) s else 0f) * c * gains[row]
        grade[row * 5 + 4] = offset
    }
    val base = clip.filter.matrix()
    val out = FloatArray(20)
    for (row in 0..2) {
        for (col in 0..4) {
            var v = if (col == 4) grade[row * 5 + 4] else 0f
            for (k in 0..2) v += grade[row * 5 + k] * base[k * 5 + col]
            out[row * 5 + col] = v
        }
    }
    out[18] = 1f
    return out
}

val FONT_NAMES = listOf("عريض", "كلاسيكي", "آلة كاتبة", "خط يد")

fun textPaint(color: Int, sizePx: Float, font: Int = 0) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
    this.color = color
    textSize = sizePx
    typeface = when (font) {
        1 -> Typeface.create(Typeface.SERIF, Typeface.BOLD)
        2 -> Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        3 -> Typeface.create("cursive", Typeface.BOLD)
        else -> Typeface.DEFAULT_BOLD
    }
    setShadowLayer(sizePx * 0.12f, 0f, sizePx * 0.04f, Color.argb(190, 0, 0, 0))
}

const val TEXT_ANIM_MS = 400L

private val images = LruCache<String, Bitmap>(12)

fun loadImage(context: Context, uri: String): Bitmap? = images.get(uri) ?: runCatching {
    ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, Uri.parse(uri))) { decoder, info, _ ->
        // Software bitmaps can be drawn on any canvas; very large photos are reduced.
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val longest = maxOf(info.size.width, info.size.height)
        if (longest > 1440) decoder.setTargetSampleSize(longest / 1440 + 1)
    }
}.getOrNull()?.also { images.put(uri, it) }

/** Draws every layer above the video: pictures, texts and the signature. */
fun drawLayers(context: Context, canvas: Canvas, w: Float, h: Float, project: Project, ms: Long, signature: Boolean) {
    for (item in project.images) {
        if (ms < item.startMs || ms >= item.endMs) continue
        val bitmap = loadImage(context, item.uri) ?: continue
        val width = w * item.scale
        val height = width * bitmap.height / bitmap.width
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        paint.alpha = (item.alpha * 255).toInt()
        canvas.save()
        val (px, py) = positionAt(item.path, ms - item.startMs, item.x, item.y)
        canvas.translate(w * px, h * py)
        canvas.rotate(item.rotation)
        canvas.drawBitmap(bitmap, null, RectF(-width / 2, -height / 2, width / 2, height / 2), paint)
        canvas.restore()
    }
    for (t in project.texts) {
        if (ms < t.startMs || ms >= t.endMs) continue
        val p = ((ms - t.startMs).toFloat() / TEXT_ANIM_MS).coerceIn(0f, 1f)
        val paint = textPaint(t.color, w * t.size, t.font)
        val width = (w * 0.9f).toInt()
        val layout = StaticLayout.Builder.obtain(t.text, 0, t.text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .build()
        var dy = 0f
        var scale = 1f
        var alpha = 1f
        when (t.anim) {
            TextAnim.NONE -> Unit
            TextAnim.FADE -> alpha = p
            TextAnim.POP -> scale = if (p < 0.7f) 0.3f + 1.2f * p else 1.14f - 0.14f * ((p - 0.7f) / 0.3f)
            TextAnim.SLIDE -> {
                alpha = p
                dy = (1 - p) * (1 - p) * h * 0.08f
            }
        }
        canvas.save()
        val (px, py) = positionAt(t.path, ms - t.startMs, t.x, t.y)
        canvas.translate(w * px, h * py + dy)
        canvas.scale(scale, scale)
        canvas.saveLayerAlpha(-w, -h, w, h, (alpha * 255).toInt())
        if (t.boxed) {
            var widest = 0f
            for (line in 0 until layout.lineCount) widest = maxOf(widest, layout.getLineWidth(line))
            val pad = w * t.size * 0.3f
            val box = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = if (t.color == Color.BLACK) Color.argb(220, 255, 255, 255) else Color.argb(170, 0, 0, 0)
            }
            canvas.drawRoundRect(
                RectF(-widest / 2 - pad, -layout.height / 2f - pad / 2, widest / 2 + pad, layout.height / 2f + pad / 2),
                pad, pad, box
            )
        }
        canvas.translate(-width / 2f, -layout.height / 2f)
        layout.draw(canvas)
        canvas.restore()
        canvas.restore()
    }
    if (signature) {
        val paint = textPaint(Color.argb(180, 255, 255, 255), min(w, h) * 0.032f)
        canvas.drawText(SIGNATURE, w - paint.measureText(SIGNATURE) - w * 0.035f, h - min(w, h) * 0.04f, paint)
    }
}
