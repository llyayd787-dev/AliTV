@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.flashingmotion.app

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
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

private fun mediaFile(context: Context, extension: String): File {
    val dir = File(context.filesDir, "media").apply { mkdirs() }
    return File(dir, "${newId()}.$extension")
}

const val FREEZE_MAX_MS = 6000L

/**
 * Turns the frame at [atMs] into a short still video, so it behaves like any other clip.
 * Must be called on the main thread; so is [onResult], with null on failure.
 */
fun makeFreeze(context: Context, uri: String, atMs: Long, onResult: (Uri?) -> Unit) {
    val image = mediaFile(context, "png")
    val output = mediaFile(context, "mp4")
    try {
        val retriever = MediaMetadataRetriever()
        val frame = try {
            retriever.setDataSource(context, Uri.parse(uri))
            retriever.getFrameAtTime(atMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST)
        } finally {
            retriever.release()
        } ?: error("no frame")
        image.outputStream().use { frame.compress(Bitmap.CompressFormat.PNG, 100, it) }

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
private const val REVERSE_FPS = 24

/** Re-encodes [fromMs]..[toMs] backwards, without sound. Slow: run it off the main thread. */
fun makeReverse(context: Context, uri: String, fromMs: Long, toMs: Long, onProgress: (Int) -> Unit): Uri {
    val output = mediaFile(context, "mp4")
    val retriever = MediaMetadataRetriever()
    var codec: MediaCodec? = null
    var muxer: MediaMuxer? = null
    var finished = false
    try {
        retriever.setDataSource(context, Uri.parse(uri))
        fun frame(ms: Long) = retriever.getFrameAtTime(ms * 1000, MediaMetadataRetriever.OPTION_CLOSEST)
        val first = frame(toMs - 1) ?: error("تعذر قراءة الفيديو")
        val k = minOf(1f, 1280f / maxOf(first.width, first.height))
        val width = (first.width * k).toInt() / 16 * 16
        val height = (first.height * k).toInt() / 16 * 16

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, width * height * 6)
            setInteger(MediaFormat.KEY_FRAME_RATE, REVERSE_FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec = encoder
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoder.start()
        val writer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        muxer = writer

        val info = MediaCodec.BufferInfo()
        var track = -1
        fun drain(untilEnd: Boolean) {
            var idle = 0
            while (true) {
                val index = encoder.dequeueOutputBuffer(info, 10_000)
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (!untilEnd) return
                    if (++idle > 500) error("توقف المرمّز")
                } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = writer.addTrack(encoder.outputFormat)
                    writer.start()
                } else if (index >= 0) {
                    val data = encoder.getOutputBuffer(index)!!
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                        writer.writeSampleData(track, data, info)
                    }
                    encoder.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }

        fun inputBuffer(): Int {
            repeat(500) {
                val index = encoder.dequeueInputBuffer(10_000)
                if (index >= 0) return index
                drain(false)
            }
            error("توقف المرمّز")
        }

        val frames = ((toMs - fromMs) * REVERSE_FPS / 1000).toInt().coerceAtLeast(2)
        val pixels = IntArray(width * height)
        for (i in 0 until frames) {
            val at = toMs - 1 - (toMs - fromMs - 1) * i / (frames - 1)
            val bitmap = frame(at) ?: continue
            val scaled = Bitmap.createScaledBitmap(bitmap, width, height, true)
            scaled.getPixels(pixels, 0, width, 0, 0, width, height)
            val index = inputBuffer()
            val image = encoder.getInputImage(index)!!
            val (yPlane, uPlane, vPlane) = image.planes
            for (row in 0 until height) {
                for (col in 0 until width) {
                    val c = pixels[row * width + col]
                    val r = c shr 16 and 255
                    val g = c shr 8 and 255
                    val b = c and 255
                    val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                    yPlane.buffer.put(row * yPlane.rowStride + col * yPlane.pixelStride, y.toByte())
                    if (row % 2 == 0 && col % 2 == 0) {
                        val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                        val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                        uPlane.buffer.put(row / 2 * uPlane.rowStride + col / 2 * uPlane.pixelStride, u.toByte())
                        vPlane.buffer.put(row / 2 * vPlane.rowStride + col / 2 * vPlane.pixelStride, v.toByte())
                    }
                }
            }
            encoder.queueInputBuffer(index, 0, width * height * 3 / 2, i * 1_000_000L / REVERSE_FPS, 0)
            drain(false)
            onProgress((i + 1) * 100 / frames)
        }
        encoder.queueInputBuffer(inputBuffer(), 0, 0, frames * 1_000_000L / REVERSE_FPS, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        drain(true)
        writer.stop()
        finished = true
        return Uri.fromFile(output)
    } finally {
        retriever.release()
        runCatching { codec?.stop() }
        codec?.release()
        runCatching { muxer?.release() }
        if (!finished) output.delete()
    }
}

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
