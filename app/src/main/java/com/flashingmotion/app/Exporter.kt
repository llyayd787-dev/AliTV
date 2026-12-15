@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.flashingmotion.app

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.MatrixTransformation
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.OverlaySettings
import androidx.media3.effect.Presentation
import androidx.media3.effect.RgbMatrix
import androidx.media3.effect.SpeedChangeEffect
import androidx.media3.effect.TextureOverlay
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.google.common.collect.ImmutableList
import java.io.File
import java.nio.ByteBuffer
import kotlin.concurrent.thread

data class ExportOptions(val shortSide: Int = 1080, val fps: Int = 30, val quality: Int = 1) {
    fun size(ratio: Ratio): Pair<Int, Int> {
        val k = shortSide.toFloat() / minOf(ratio.width, ratio.height)
        fun even(v: Float) = (v / 2).toInt() * 2
        return even(ratio.width * k) to even(ratio.height * k)
    }

    fun bitrate(ratio: Ratio): Int {
        val (w, h) = size(ratio)
        val bitsPerPixel = floatArrayOf(0.08f, 0.14f, 0.24f)[quality]
        return (w.toLong() * h * fps * bitsPerPixel).toLong().coerceAtMost(80_000_000L).toInt()
    }
}

/** Resolutions (short side) this phone's H.264 encoder can really produce for [ratio] at [fps]. */
fun supportedShortSides(ratio: Ratio, fps: Int): List<Int> {
    val capabilities = runCatching {
        android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { it.isEncoder && it.supportedTypes.any { t -> t.equals("video/avc", true) } }
            .map { it.getCapabilitiesForType("video/avc").videoCapabilities }
    }.getOrNull().orEmpty()
    return listOf(720, 1080, 1440, 2160).filter { side ->
        val (w, h) = ExportOptions(side, fps).size(ratio)
        side <= 1080 || capabilities.any { it.isSizeSupported(w, h) && it.supportedFrameRates.contains(fps) }
    }
}

private fun volumeProcessor(volume: Float): AudioProcessor = ChannelMixingAudioProcessor().apply {
    // Always output stereo so clips with different channel counts can be joined.
    putChannelMixingMatrix(ChannelMixingMatrix(1, 2, floatArrayOf(volume, volume)))
    putChannelMixingMatrix(ChannelMixingMatrix(2, 2, floatArrayOf(volume, 0f, 0f, volume)))
}

/** Applies fade in / out; [offsetMs] is where this item starts inside the faded span. */
private class FadeProcessor(
    private val offsetMs: Long,
    private val totalMs: Long,
    private val fadeInMs: Long,
    private val fadeOutMs: Long
) : BaseAudioProcessor() {
    private var frames = 0L

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val output = replaceOutputBuffer(inputBuffer.remaining())
        val channels = inputAudioFormat.channelCount
        while (inputBuffer.remaining() >= 2 * channels) {
            val ms = offsetMs + frames * 1000 / inputAudioFormat.sampleRate
            val gain = fadeGain(ms, totalMs, fadeInMs, fadeOutMs)
            repeat(channels) { output.putShort((inputBuffer.short * gain).toInt().toShort()) }
            frames++
        }
        output.flip()
    }

    override fun onFlush() {
        frames = 0
    }
}

/** Converts a 4x5 matrix into the column-major 4x4 that Media3 expects. */
private fun rgbEffect(m: FloatArray): RgbMatrix {
    val gl = FloatArray(16)
    for (row in 0..2) {
        for (col in 0..2) gl[col * 4 + row] = m[row * 5 + col]
        gl[12 + row] = m[row * 5 + 4]
    }
    gl[15] = 1f
    return RgbMatrix { _, _ -> gl }
}

private class LayersOverlay(
    private val context: Context,
    private val project: Project,
    private val signature: Boolean,
    private val width: Int,
    private val height: Int
) : BitmapOverlay() {
    private var key: String? = null
    private val bitmap: Bitmap by lazy { Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888) }

    override fun getBitmap(presentationTimeUs: Long): Bitmap {
        val ms = presentationTimeUs / 1000
        // Redraw only when the visible texts change or one of them is animating.
        val pictures = project.images.filter { ms >= it.startMs && ms < it.endMs }
            .joinToString { if (it.path.isEmpty()) it.id else "${it.id}@$ms" }
        val moving = if (frameAt(project, ms).progress >= 0f) "t$ms" else ""
        val newKey = moving + pictures + "|" + project.texts.filter { ms >= it.startMs && ms < it.endMs }.joinToString {
            val moving = it.path.isNotEmpty() || (it.anim != TextAnim.NONE && ms - it.startMs < TEXT_ANIM_MS + 50)
            if (moving) "${it.id}@$ms" else it.id
        }
        if (newKey != key) {
            key = newKey
            bitmap.eraseColor(Color.TRANSPARENT)
            drawLayers(context, Canvas(bitmap), width.toFloat(), height.toFloat(), project, ms, signature)
        }
        return bitmap
    }
}

private class SolidOverlay(
    color: Int,
    width: Int,
    height: Int,
    private val alphaAt: (Long) -> Float
) : BitmapOverlay() {
    private val solid = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    override fun getBitmap(presentationTimeUs: Long): Bitmap = solid

    override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings =
        OverlaySettings.Builder().setAlphaScale(alphaAt(presentationTimeUs / 1000)).build()
}

fun buildComposition(context: Context, project: Project, signature: Boolean, options: ExportOptions): Composition {
    val (width, height) = options.size(project.ratio)
    val presentation = Presentation.createForWidthAndHeight(width, height, Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP)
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
        if (clip.fadeInMs > 0 || clip.fadeOutMs > 0) {
            audio += FadeProcessor(0, clip.durationMs, clip.fadeInMs, clip.fadeOutMs)
        }
        video += FrameDropEffect.createDefaultFrameDropEffect(options.fps.toFloat())
        video += presentation
        if (clip.filter != Filter.NONE || clip.adjust != Adjust()) video += rgbEffect(colorMatrix(clip))
        if (clip.look.active) video += LookEffect(context, clip.look)
        EditedMediaItem.Builder(media).setEffects(Effects(audio, video)).build()
    }

    val total = project.durationMs
    val sequences = mutableListOf(EditedMediaItemSequence.Builder(items).build())
    fun audioItem(uri: String, fromMs: Long, toMs: Long, processors: List<AudioProcessor>): EditedMediaItem {
        val media = MediaItem.Builder()
            .setUri(Uri.parse(uri))
            .setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder().setStartPositionMs(fromMs).setEndPositionMs(toMs).build()
            )
            .build()
        return EditedMediaItem.Builder(media).setRemoveVideo(true).setEffects(Effects(processors, emptyList())).build()
    }

    project.music?.let { uri ->
        // Repeat the track until the video ends, trimming the last copy.
        val length = videoDuration(context, Uri.parse(uri))
        val from = project.musicStartMs.coerceIn(0L, (length - 200).coerceAtLeast(0L))
        if (length - from > 100) {
            val copies = mutableListOf<EditedMediaItem>()
            var at = 0L
            while (at < total && copies.size < 200) {
                val part = minOf(length - from, total - at)
                val audio = mutableListOf(volumeProcessor(project.musicVolume))
                if (project.musicFade) audio += FadeProcessor(at, total, 800, 1500)
                copies += audioItem(uri, from, from + part, audio)
                at += part
            }
            sequences += EditedMediaItemSequence.Builder(copies).build()
        }
    }

    // Each sound effect or voice-over is its own track that starts after a gap.
    for (sound in project.sounds) {
        val length = minOf(sound.durationMs, total - sound.startMs)
        if (length < 50) continue
        val track = EditedMediaItemSequence.Builder()
        if (sound.startMs > 0) track.addGap(sound.startMs * 1000)
        track.addItem(
            audioItem(sound.uri, sound.trimStartMs, sound.trimStartMs + length, listOf(volumeProcessor(sound.volume)))
        )
        sequences += track.build()
    }

    // Time-based effects run on the joined timeline.
    val aspect = width.toFloat() / height
    val timeline = mutableListOf<Effect>()
    if (project.clips.any { it.keyframes.isNotEmpty() || it.fx != Fx.NONE || it.transition != Transition.NONE }) {
        timeline += MatrixTransformation { timeUs ->
            val f = frameAt(project, timeUs / 1000)
            Matrix().apply {
                postScale(f.scale * aspect, f.scale)
                postRotate(-f.rotation)
                postScale(1f / aspect, 1f)
                postTranslate(f.x * 2f, -f.y * 2f)
            }
        }
    }
    val overlays = mutableListOf<TextureOverlay>()
    if (project.clips.any { it.transition.black }) {
        overlays += SolidOverlay(Color.BLACK, width, height) { frameAt(project, it).black }
    }
    if (project.clips.any { it.transition.white || it.fx == Fx.GLITCH }) {
        overlays += SolidOverlay(Color.WHITE, width, height) { frameAt(project, it).white }
    }
    if (project.texts.isNotEmpty() || project.images.isNotEmpty() || signature || project.clips.any { it.transition.fromPrevious }) {
        overlays += LayersOverlay(context, project, signature, width, height)
    }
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
        options: ExportOptions,
        onProgress: (Int) -> Unit,
        onDone: (Uri) -> Unit,
        onFail: (String) -> Unit
    ) {
        val file = File(context.cacheDir, "export-${System.currentTimeMillis()}.mp4")
        output = file
        val encoder = DefaultEncoderFactory.Builder(context)
            .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(options.bitrate(project.ratio)).build())
            .setEnableFallback(true)
            .build()
        val t = Transformer.Builder(context)
            .setEncoderFactory(encoder)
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
            t.start(buildComposition(context, project, signature, options), file.absolutePath)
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
