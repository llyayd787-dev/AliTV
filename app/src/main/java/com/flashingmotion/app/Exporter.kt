@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.flashingmotion.app

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.MatrixTransformation
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.OverlaySettings
import androidx.media3.effect.Presentation
import androidx.media3.effect.RgbMatrix
import androidx.media3.effect.SpeedChangeEffect
import androidx.media3.effect.TextureOverlay
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import com.google.common.collect.ImmutableList
import java.io.File
import kotlin.concurrent.thread

const val FLASH_MS = 220L
const val PUNCH_MS = 320L
const val SIGNATURE = "✦ Flashing Motion"

private fun volumeProcessor(volume: Float): AudioProcessor = ChannelMixingAudioProcessor().apply {
    // Always output stereo so clips with different channel counts can be joined.
    putChannelMixingMatrix(ChannelMixingMatrix(1, 2, floatArrayOf(volume, volume)))
    putChannelMixingMatrix(ChannelMixingMatrix(2, 2, floatArrayOf(volume, 0f, 0f, volume)))
}

/** Converts the shared 4x5 matrix into the column-major 4x4 that Media3 expects. */
private fun rgbEffect(filter: Filter): RgbMatrix {
    val m = filter.matrix()
    val gl = FloatArray(16)
    for (row in 0..2) {
        for (col in 0..2) gl[col * 4 + row] = m[row * 5 + col]
        gl[12 + row] = m[row * 5 + 4]
    }
    gl[15] = 1f
    return RgbMatrix { _, _ -> gl }
}

fun textPaint(color: Int, sizePx: Float) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
    this.color = color
    textSize = sizePx
    typeface = Typeface.DEFAULT_BOLD
    setShadowLayer(sizePx * 0.12f, 0f, sizePx * 0.04f, Color.argb(190, 0, 0, 0))
}

private class TextsOverlay(private val project: Project, private val signature: Boolean) : BitmapOverlay() {
    private var key: String? = null
    private lateinit var bitmap: Bitmap

    override fun getBitmap(presentationTimeUs: Long): Bitmap {
        val ms = presentationTimeUs / 1000
        val active = project.texts.filter { ms >= it.startMs && ms < it.endMs }
        val newKey = active.joinToString { it.id }
        if (newKey != key) {
            key = newKey
            val w = project.ratio.width
            val h = project.ratio.height
            bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            for (t in active) {
                val paint = textPaint(t.color, w * t.size)
                val layout = StaticLayout.Builder.obtain(t.text, 0, t.text.length, paint, (w * 0.9f).toInt())
                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .build()
                canvas.save()
                canvas.translate(w * 0.05f, h * t.y - layout.height / 2f)
                layout.draw(canvas)
                canvas.restore()
            }
            if (signature) {
                val paint = textPaint(Color.argb(180, 255, 255, 255), w * 0.032f)
                canvas.drawText(SIGNATURE, w - paint.measureText(SIGNATURE) - w * 0.035f, h - w * 0.04f, paint)
            }
        }
        return bitmap
    }
}

private class FlashOverlay(ratio: Ratio, private val startsMs: List<Long>) : BitmapOverlay() {
    private val white = Bitmap.createBitmap(ratio.width, ratio.height, Bitmap.Config.ARGB_8888)
        .apply { eraseColor(Color.WHITE) }

    override fun getBitmap(presentationTimeUs: Long): Bitmap = white

    override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings =
        OverlaySettings.Builder().setAlphaScale(flashAlpha(startsMs, presentationTimeUs / 1000)).build()
}

fun flashAlpha(startsMs: List<Long>, ms: Long): Float {
    val since = startsMs.map { ms - it }.firstOrNull { it in 0 until FLASH_MS } ?: return 0f
    return 1f - since.toFloat() / FLASH_MS
}

fun punchScale(startsMs: List<Long>, ms: Long): Float {
    val since = startsMs.map { ms - it }.firstOrNull { it in 0 until PUNCH_MS } ?: return 1f
    val left = 1f - since.toFloat() / PUNCH_MS
    return 1f + 0.22f * left * left
}

fun Project.flashStarts(): List<Long> = clips.indices.filter { clips[it].flash }.map { startOf(it) }
fun Project.punchStarts(): List<Long> = clips.indices.filter { clips[it].punch }.map { startOf(it) }

fun buildComposition(project: Project, signature: Boolean): Composition {
    val presentation = Presentation.createForWidthAndHeight(
        project.ratio.width, project.ratio.height, Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP
    )
    val items = project.clips.map { clip ->
        val media = MediaItem.Builder()
            .setUri(Uri.parse(clip.uri))
            .setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(clip.startMs)
                    .setEndPositionMs(clip.endMs)
                    .build()
            )
            .build()
        val video = mutableListOf<Effect>()
        val audio = mutableListOf<AudioProcessor>()
        if (clip.speed != 1f) {
            video += SpeedChangeEffect(clip.speed)
            audio += SonicAudioProcessor().apply { setSpeed(clip.speed) }
        }
        audio += volumeProcessor(clip.volume)
        video += presentation
        if (clip.filter != Filter.NONE) video += rgbEffect(clip.filter)
        EditedMediaItem.Builder(media).setEffects(Effects(audio, video)).build()
    }

    val sequences = mutableListOf(EditedMediaItemSequence(items))
    project.music?.let { uri ->
        val music = EditedMediaItem.Builder(MediaItem.fromUri(Uri.parse(uri)))
            .setRemoveVideo(true)
            .setEffects(Effects(listOf(volumeProcessor(project.musicVolume)), emptyList()))
            .build()
        sequences += EditedMediaItemSequence(listOf(music), /* isLooping= */ true)
    }

    // Time-based effects run on the joined timeline.
    val timeline = mutableListOf<Effect>()
    val punches = project.punchStarts()
    if (punches.isNotEmpty()) {
        timeline += MatrixTransformation { timeUs ->
            val s = punchScale(punches, timeUs / 1000)
            Matrix().apply { postScale(s, s) }
        }
    }
    val overlays = mutableListOf<TextureOverlay>()
    val flashes = project.flashStarts()
    if (flashes.isNotEmpty()) overlays += FlashOverlay(project.ratio, flashes)
    if (project.texts.isNotEmpty() || signature) overlays += TextsOverlay(project, signature)
    if (overlays.isNotEmpty()) timeline += OverlayEffect(ImmutableList.copyOf(overlays))

    return Composition.Builder(sequences)
        .setEffects(Effects(emptyList(), timeline))
        .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
        .experimentalSetForceAudioTrack(true)
        .build()
}

/** Runs one export. All calls and callbacks happen on the main thread. */
class Exporter(private val context: Context) {
    private var transformer: Transformer? = null
    private var output: File? = null
    private val handler = Handler(Looper.getMainLooper())

    fun start(
        project: Project,
        signature: Boolean,
        onProgress: (Int) -> Unit,
        onDone: (Uri) -> Unit,
        onFail: (String) -> Unit
    ) {
        val file = File(context.cacheDir, "export-${System.currentTimeMillis()}.mp4")
        output = file
        val t = Transformer.Builder(context)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    transformer = null
                    thread {
                        val saved = runCatching { publish(file, project.name) }
                        handler.post {
                            saved.onSuccess(onDone).onFailure { onFail(it.message ?: "تعذر الحفظ") }
                        }
                    }
                }

                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    transformer = null
                    file.delete()
                    onFail(exportException.errorCodeName)
                }
            })
            .build()
        transformer = t
        try {
            t.start(buildComposition(project, signature), file.absolutePath)
        } catch (e: Exception) {
            transformer = null
            onFail(e.message ?: "تعذر بدء التصدير")
            return
        }
        val holder = ProgressHolder()
        handler.post(object : Runnable {
            override fun run() {
                val running = transformer ?: return
                if (running.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) onProgress(holder.progress)
                handler.postDelayed(this, 300)
            }
        })
    }

    fun cancel() {
        transformer?.cancel()
        transformer = null
        output?.delete()
    }

    private fun publish(file: File, name: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "$name-${System.currentTimeMillis()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/Flashing Motion")
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: error("تعذر إنشاء الملف")
        try {
            resolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        } finally {
            file.delete()
        }
        return uri
    }
}
