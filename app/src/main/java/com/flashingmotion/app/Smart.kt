package com.flashingmotion.app

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.annotation.RequiresApi
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread
import kotlin.coroutines.resume

/* The "smart" tools. All the slow functions here must run off the main thread. */

fun mediaFile(context: Context, extension: String): File {
    val dir = File(context.filesDir, "media").apply { mkdirs() }
    return File(dir, "${newId()}.$extension")
}

private fun <T> withRetriever(context: Context, uri: String, block: (MediaMetadataRetriever) -> T): T {
    val r = MediaMetadataRetriever()
    return try {
        r.setDataSource(context, Uri.parse(uri))
        block(r)
    } finally {
        r.release()
    }
}

private fun MediaMetadataRetriever.frame(ms: Long): Bitmap? =
    getFrameAtTime(ms * 1000, MediaMetadataRetriever.OPTION_CLOSEST)

private fun gray(source: Bitmap, width: Int): Gray {
    val height = (source.height * width / source.width).coerceAtLeast(8)
    val small = Bitmap.createScaledBitmap(source, width, height, true)
    val pixels = IntArray(width * height)
    small.getPixels(pixels, 0, width, 0, 0, width, height)
    for (i in pixels.indices) {
        val c = pixels[i]
        pixels[i] = ((c shr 16 and 255) * 77 + (c shr 8 and 255) * 150 + (c and 255) * 29) shr 8
    }
    return Gray(width, height, pixels)
}

/** Position of [at] inside the audio track of [source], or null if there is no track the MP4 muxer accepts. */
private fun aacTrack(source: MediaExtractor): Int? = (0 until source.trackCount).firstOrNull {
    source.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_AAC
}

/**
 * Re-encodes [fromMs]..[toMs] one frame at a time. [timeOf] chooses the source time of each output frame and
 * [process] edits it. With [keepAudio] the original AAC sound is copied next to the new picture.
 */
fun renderVideo(
    context: Context,
    uri: String,
    fromMs: Long,
    toMs: Long,
    fps: Int,
    keepAudio: Boolean,
    timeOf: (Int, Int) -> Long,
    onProgress: (Int) -> Unit,
    process: (Bitmap, Int) -> Bitmap
): Uri {
    val output = mediaFile(context, "mp4")
    var codec: MediaCodec? = null
    var muxer: MediaMuxer? = null
    var audio: MediaExtractor? = null
    var finished = false
    try {
        return withRetriever(context, uri) { retriever ->
            val first = retriever.frame(timeOf(0, 2)) ?: error("تعذر قراءة الفيديو")
            val k = minOf(1f, 1280f / maxOf(first.width, first.height))
            val width = (first.width * k).toInt() / 16 * 16
            val height = (first.height * k).toInt() / 16 * 16

            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_BIT_RATE, width * height * 6)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec = encoder
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            val writer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = writer

            var audioIndex = -1
            val sound = if (keepAudio) MediaExtractor().also {
                audio = it
                it.setDataSource(context, Uri.parse(uri), null)
            } else null
            val soundTrack = sound?.let(::aacTrack)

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
                        if (sound != null && soundTrack != null) audioIndex = writer.addTrack(sound.getTrackFormat(soundTrack))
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

            val frames = ((toMs - fromMs) * fps / 1000).toInt().coerceAtLeast(2)
            val pixels = IntArray(width * height)
            var last: Bitmap = first
            for (i in 0 until frames) {
                retriever.frame(timeOf(i, frames))?.let { last = it }
                val scaled = Bitmap.createScaledBitmap(last, width, height, true)
                process(scaled, i).getPixels(pixels, 0, width, 0, 0, width, height)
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
                encoder.queueInputBuffer(index, 0, width * height * 3 / 2, i * 1_000_000L / fps, 0)
                drain(false)
                onProgress((i + 1) * 100 / frames)
            }
            encoder.queueInputBuffer(inputBuffer(), 0, 0, frames * 1_000_000L / fps, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drain(true)

            if (sound != null && soundTrack != null && audioIndex >= 0) {
                sound.selectTrack(soundTrack)
                sound.seekTo(fromMs * 1000, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                val buffer = ByteBuffer.allocate(1 shl 18)
                val sample = MediaCodec.BufferInfo()
                while (true) {
                    val size = sound.readSampleData(buffer, 0)
                    if (size < 0 || sound.sampleTime >= toMs * 1000) break
                    if (sound.sampleTime >= fromMs * 1000) {
                        sample.set(0, size, sound.sampleTime - fromMs * 1000, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                        writer.writeSampleData(audioIndex, buffer, sample)
                    }
                    sound.advance()
                }
            }
            writer.stop()
            finished = true
            Uri.fromFile(output)
        }
    } finally {
        runCatching { codec?.stop() }
        codec?.release()
        runCatching { muxer?.release() }
        audio?.release()
        if (!finished) output.delete()
    }
}

const val SMART_MAX_MS = 15_000L
private const val SMART_FPS = 24

private fun forward(fromMs: Long, toMs: Long): (Int, Int) -> Long = { i, count -> fromMs + (toMs - fromMs) * i / count }

/** Keeps the people in the picture and replaces everything else. */
fun removeBackground(
    context: Context,
    clip: Clip,
    color: Int,
    backImage: String?,
    onProgress: (Int) -> Unit
): Uri {
    val segmenter = Segmentation.getClient(
        SelfieSegmenterOptions.Builder().setDetectorMode(SelfieSegmenterOptions.STREAM_MODE).build()
    )
    val background = backImage?.let { loadImage(context, it) }
    try {
        return renderVideo(
            context, clip.uri, clip.startMs, clip.endMs, SMART_FPS, true, forward(clip.startMs, clip.endMs), onProgress
        ) { frame, _ ->
            val mask = Tasks.await(segmenter.process(InputImage.fromBitmap(frame, 0)))
            val buffer = mask.buffer
            buffer.rewind()
            val confidence = buffer.asFloatBuffer()
            val alpha = IntArray(mask.width * mask.height) {
                (((confidence.get(it) - 0.3f) / 0.4f).coerceIn(0f, 1f) * 255).toInt() shl 24
            }
            val matte = Bitmap.createBitmap(alpha, mask.width, mask.height, Bitmap.Config.ARGB_8888)

            val w = frame.width
            val h = frame.height
            val person = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val cut = Canvas(person)
            cut.drawBitmap(frame, 0f, 0f, null)
            val keep = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN)
            }
            cut.drawBitmap(matte, null, RectF(0f, 0f, w.toFloat(), h.toFloat()), keep)

            val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(result)
            canvas.drawColor(color)
            if (background != null) {
                val k = maxOf(w.toFloat() / background.width, h.toFloat() / background.height)
                val bw = background.width * k
                val bh = background.height * k
                canvas.drawBitmap(
                    background, null, RectF((w - bw) / 2, (h - bh) / 2, (w + bw) / 2, (h + bh) / 2),
                    Paint(Paint.FILTER_BITMAP_FLAG)
                )
            }
            canvas.drawBitmap(person, 0f, 0f, null)
            result
        }
    } finally {
        segmenter.close()
    }
}

/** Smooths out hand shake by measuring how the picture moves and shifting it back. */
fun stabilize(context: Context, clip: Clip, onProgress: (Int) -> Unit): Uri {
    val from = clip.startMs
    val to = clip.endMs
    val frames = ((to - from) * SMART_FPS / 1000).toInt().coerceAtLeast(2)
    val pathX = FloatArray(frames)
    val pathY = FloatArray(frames)
    withRetriever(context, clip.uri) { r ->
        var previous: Gray? = null
        for (i in 0 until frames) {
            val current = r.frame(forward(from, to)(i, frames))?.let { gray(it, 96) } ?: previous
            if (i > 0) {
                val (dx, dy) = if (previous != null && current != null) frameShift(previous!!, current, 8) else 0 to 0
                pathX[i] = pathX[i - 1] + dx.toFloat() / 96
                pathY[i] = pathY[i - 1] + dy.toFloat() / (current?.height ?: 96)
            }
            previous = current
            onProgress((i + 1) * 40 / frames)
        }
    }
    val smoothX = movingAverage(pathX, 12)
    val smoothY = movingAverage(pathY, 12)
    val zoom = 1.12f
    val margin = (zoom - 1f) / 2f
    return renderVideo(context, clip.uri, from, to, SMART_FPS, true, forward(from, to), { onProgress(40 + it * 60 / 100) }) { frame, i ->
        val w = frame.width.toFloat()
        val h = frame.height.toFloat()
        val dx = (smoothX[i] - pathX[i]).coerceIn(-margin, margin) * w
        val dy = (smoothY[i] - pathY[i]).coerceIn(-margin, margin) * h
        val result = Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888)
        Canvas(result).drawBitmap(
            frame, null,
            RectF(-w * margin + dx, -h * margin + dy, w * (1 + margin) + dx, h * (1 + margin) + dy),
            Paint(Paint.FILTER_BITMAP_FLAG)
        )
        result
    }
}

/**
 * Follows whatever is under ([x], [y]) of the output frame from [fromMs] to [toMs] on the timeline.
 * Returned times are relative to [fromMs]. Zoom and keyframe moves of the clip are not taken into account.
 */
fun trackPoint(
    context: Context,
    project: Project,
    fromMs: Long,
    toMs: Long,
    x: Float,
    y: Float,
    onProgress: (Int) -> Unit
): List<TrackPoint> {
    val index = project.indexAt(fromMs)
    val clip = project.clips.getOrNull(index) ?: return emptyList()
    val clipStart = project.startOf(index)
    val end = minOf(toMs, clipStart + clip.durationMs)
    val step = 100L
    val result = ArrayList<TrackPoint>()
    withRetriever(context, clip.uri) { r ->
        var tracker: Tracker? = null
        var at = fromMs
        var scaleX = 1f
        var scaleY = 1f
        while (at < end) {
            val frame = r.frame(clip.startMs + ((at - clipStart) * clip.speed).toLong())
            if (frame != null) {
                val small = gray(frame, 160)
                val active = tracker
                if (active == null) {
                    // The video is centre-cropped to fill the project frame.
                    val k = maxOf(project.ratio.width.toFloat() / frame.width, project.ratio.height.toFloat() / frame.height)
                    scaleX = frame.width * k / project.ratio.width
                    scaleY = frame.height * k / project.ratio.height
                    val sx = (x - 0.5f) / scaleX + 0.5f
                    val sy = (y - 0.5f) / scaleY + 0.5f
                    tracker = Tracker(small, (sx * small.width).toInt(), (sy * small.height).toInt())
                    result.add(TrackPoint(at - fromMs, x, y))
                } else {
                    val (px, py) = active.next(small)
                    result.add(
                        TrackPoint(
                            at - fromMs,
                            (px.toFloat() / small.width - 0.5f) * scaleX + 0.5f,
                            (py.toFloat() / small.height - 0.5f) * scaleY + 0.5f
                        )
                    )
                }
            }
            at += step
            onProgress(((at - fromMs) * 100 / (end - fromMs).coerceAtLeast(1)).toInt().coerceAtMost(100))
        }
    }
    return result
}

/** Decodes [fromMs]..[toMs] of a file's sound to mono; returns the samples and their rate. */
fun decodeMono(context: Context, uri: String, fromMs: Long, toMs: Long): Pair<FloatArray, Int> {
    val extractor = MediaExtractor()
    var codec: MediaCodec? = null
    try {
        extractor.setDataSource(context, Uri.parse(uri), null)
        val track = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        } ?: error("لا يوجد صوت في هذا الملف")
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        extractor.seekTo(fromMs * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        val decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        codec = decoder
        decoder.configure(format, null, null, 0)
        decoder.start()

        var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var out = FloatArray(0)
        var size = 0
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var idle = 0
        while (idle < 500) {
            if (!inputDone) {
                val index = decoder.dequeueInputBuffer(5_000)
                if (index >= 0) {
                    val read = extractor.readSampleData(decoder.getInputBuffer(index)!!, 0)
                    if (read < 0 || extractor.sampleTime > toMs * 1000) {
                        decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        decoder.queueInputBuffer(index, 0, read, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val index = decoder.dequeueOutputBuffer(info, 5_000)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                rate = decoder.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                channels = decoder.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else if (index >= 0) {
                idle = 0
                // Allocated once the real rate is known, with a little head room.
                if (out.isEmpty()) out = FloatArray(((toMs - fromMs + 500) * rate / 1000).toInt())
                val buffer = decoder.getOutputBuffer(index)!!
                buffer.position(info.offset)
                buffer.limit(info.offset + info.size)
                val samples = buffer.order(ByteOrder.nativeOrder()).asShortBuffer()
                var time = info.presentationTimeUs
                var frame = 0
                while (samples.remaining() >= channels) {
                    var sum = 0f
                    repeat(channels) { sum += samples.get() / 32768f }
                    val at = time + frame * 1_000_000L / rate
                    if (at >= fromMs * 1000 && at < toMs * 1000 && size < out.size) out[size++] = sum / channels
                    frame++
                }
                decoder.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            } else idle++
        }
        return out.copyOf(size) to rate
    } finally {
        runCatching { codec?.stop() }
        codec?.release()
        extractor.release()
    }
}

private fun pcm16(samples: FloatArray): ByteArray {
    val data = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
    for (s in samples) data.putShort((s.coerceIn(-1f, 1f) * 32767).toInt().toShort())
    return data.array()
}

fun writeWav(context: Context, samples: FloatArray, rate: Int): Uri {
    val body = pcm16(samples)
    val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
    header.put("RIFF".toByteArray()).putInt(36 + body.size).put("WAVEfmt ".toByteArray())
    header.putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
    header.put("data".toByteArray()).putInt(body.size)
    val file = mediaFile(context, "wav")
    file.outputStream().use {
        it.write(header.array())
        it.write(body)
    }
    return Uri.fromFile(file)
}

fun resample(samples: FloatArray, from: Int, to: Int): FloatArray {
    if (from == to) return samples
    val step = from.toDouble() / to
    return FloatArray((samples.size / step).toInt()) {
        val at = it * step
        val i = at.toInt()
        val t = (at - i).toFloat()
        samples[i] * (1 - t) + samples[minOf(i + 1, samples.lastIndex)] * t
    }
}

/**
 * Turns a piece of 16 kHz mono speech into text with the phone's own recognition service.
 * Returns null when nothing was recognised. Must be called on the main thread.
 */
@RequiresApi(33)
suspend fun recognize(context: Context, samples: FloatArray, language: String): String? =
    suspendCancellableCoroutine { continuation ->
        val recognizer = SpeechRecognizer.createSpeechRecognizer(context)
        val pipe = ParcelFileDescriptor.createPipe()
        var done = false
        fun finish(text: String?) {
            if (done) return
            done = true
            recognizer.destroy()
            runCatching { pipe[0].close() }
            if (continuation.isActive) continuation.resume(text)
        }
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle?) =
                finish(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull())

            override fun onError(error: Int) = finish(null)
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onPartialResults(partialResults: Bundle?) = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16000)
        recognizer.startListening(intent)
        thread {
            runCatching { ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { it.write(pcm16(samples)) } }
        }
        android.os.Handler(context.mainLooper).postDelayed({ finish(null) }, 20_000)
        continuation.invokeOnCancellation { android.os.Handler(context.mainLooper).post { finish(null) } }
    }
