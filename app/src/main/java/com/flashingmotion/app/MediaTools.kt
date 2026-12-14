@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.flashingmotion.app

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import androidx.media3.common.MediaItem
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

const val FREEZE_MAX_MS = 6000L

/**
 * Turns the frame at [atMs] into a short still video, so it behaves like any other clip.
 * Must be called on the main thread; so is [onResult], with null on failure.
 */
fun makeFreeze(context: Context, uri: String, atMs: Long, onResult: (Uri?) -> Unit) {
    val frame = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, Uri.parse(uri))
            retriever.getFrameAtTime(atMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST)
        } finally {
            retriever.release()
        }
    }.getOrNull()
    if (frame == null) onResult(null) else makeStill(context, frame, onResult)
}

/** Encodes a picture as a silent video of [FREEZE_MAX_MS]. Same threading as [makeFreeze]. */
fun makeStill(context: Context, picture: Bitmap, onResult: (Uri?) -> Unit) {
    val image = mediaFile(context, "png")
    val output = mediaFile(context, "mp4")
    try {
        // Encoders want sizes that are multiples of 16.
        val width = (picture.width / 16 * 16).coerceAtLeast(16)
        val height = (picture.height / 16 * 16).coerceAtLeast(16)
        val even = Bitmap.createScaledBitmap(picture, width, height, true)
        image.outputStream().use { even.compress(Bitmap.CompressFormat.PNG, 100, it) }

        val media = MediaItem.Builder().setUri(Uri.fromFile(image)).setImageDurationMs(FREEZE_MAX_MS).build()
        val item = EditedMediaItem.Builder(media).setDurationUs(FREEZE_MAX_MS * 1000).setFrameRate(30).build()
        val composition = Composition.Builder(listOf(EditedMediaItemSequence.Builder(item).build()))
            .experimentalSetForceAudioTrack(true)
            .build()
        Transformer.Builder(context)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    image.delete()
                    onResult(Uri.fromFile(output))
                }

                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    image.delete()
                    output.delete()
                    onResult(null)
                }
            })
            .build()
            .start(composition, output.absolutePath)
    } catch (e: Exception) {
        image.delete()
        onResult(null)
    }
}

const val REVERSE_MAX_MS = 10_000L

/** Re-encodes [fromMs]..[toMs] backwards, without sound. Slow: run it off the main thread. */
fun makeReverse(context: Context, uri: String, fromMs: Long, toMs: Long, onProgress: (Int) -> Unit): Uri =
    renderVideo(
        context, uri, fromMs, toMs, 24, false,
        { i, count -> toMs - 1 - (toMs - fromMs - 1) * i / (count - 1) }, onProgress
    ) { frame, _ -> frame }

/** Records the microphone into an AAC file. */
class VoiceRecorder(private val context: Context) {
    private var recorder: MediaRecorder? = null
    private var file: File? = null

    fun start(): Boolean {
        val target = mediaFile(context, "m4a")
        @Suppress("DEPRECATION")
        val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else MediaRecorder()
        return try {
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioSamplingRate(44100)
            r.setAudioEncodingBitRate(128_000)
            r.setOutputFile(target.absolutePath)
            r.prepare()
            r.start()
            recorder = r
            file = target
            true
        } catch (e: Exception) {
            r.release()
            target.delete()
            false
        }
    }

    /** Returns the recording, or null if it was too short to be saved. */
    fun stop(): Uri? {
        val r = recorder ?: return null
        recorder = null
        val saved = runCatching { r.stop() }.isSuccess
        r.release()
        val result = file
        if (!saved) result?.delete()
        return if (saved && result != null) Uri.fromFile(result) else null
    }
}

/** Sound effects are synthesised on the device, so they are free to use anywhere. */
enum class SoundEffect(val label: String, val ms: Int) {
    WHOOSH("ووش", 600), POP("فرقعة", 150), DING("رنّة", 900), IMPACT("ضربة", 900), CLICK("تكة", 250), RISER("تصاعد", 1500);

    fun create(context: Context): Uri {
        val rate = 44100
        val count = rate * ms / 1000
        val data = ByteBuffer.allocate(44 + count * 2).order(ByteOrder.LITTLE_ENDIAN)
        data.put("RIFF".toByteArray()).putInt(36 + count * 2).put("WAVEfmt ".toByteArray())
        data.putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        data.put("data".toByteArray()).putInt(count * 2)
        val random = Random(7)
        var low = 0.0
        var phase = 0.0
        fun tone(hz: Double): Double {
            phase += 2 * PI * hz / rate
            return sin(phase)
        }
        for (i in 0 until count) {
            val t = i.toDouble() / rate
            val p = i.toDouble() / count
            val noise = random.nextDouble() * 2 - 1
            val v = when (this) {
                WHOOSH -> {
                    low += (noise - low) * (0.02 + 0.3 * sin(PI * p))
                    low * sin(PI * p) * 1.8
                }
                POP -> tone(300 + 700 * p) * exp(-t * 30)
                DING -> (tone(1320.0) * 0.7 + sin(2 * PI * 2640 * t) * 0.3) * exp(-t * 5)
                IMPACT -> tone(90 - 50 * p) * exp(-t * 4) + noise * exp(-t * 25) * 0.5
                CLICK -> noise * exp(-t * 200)
                RISER -> (tone(150 + 900 * p * p) * 0.6 + noise * 0.15) * p
            }
            val fade = minOf(1.0, (count - i) / (rate * 0.01))
            data.putShort((v.coerceIn(-1.0, 1.0) * fade * 26000).toInt().toShort())
        }
        val file = mediaFile(context, "wav")
        file.writeBytes(data.array())
        return Uri.fromFile(file)
    }
}
