package com.flashingmotion.app

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.nio.ByteOrder
import kotlin.math.sqrt

private const val WINDOW_MS = 20

/** Decodes the song and returns the moments where its loudness jumps. Slow: run off the main thread. */
fun detectBeats(context: Context, uri: String): List<Long> {
    val extractor = MediaExtractor()
    var codec: MediaCodec? = null
    try {
        extractor.setDataSource(context, Uri.parse(uri), null)
        val track = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        } ?: return emptyList()
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        val decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        codec = decoder
        decoder.configure(format, null, null, 0)
        decoder.start()

        var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val energies = ArrayList<Float>()
        var sum = 0.0
        var count = 0
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var idle = 0
        // Ten minutes is plenty for an edit.
        val limit = 10 * 60 * 1000 / WINDOW_MS
        while (energies.size < limit && idle < 500) {
            if (!inputDone) {
                val index = decoder.dequeueInputBuffer(5_000)
                if (index >= 0) {
                    val size = extractor.readSampleData(decoder.getInputBuffer(index)!!, 0)
                    if (size < 0) {
                        decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        decoder.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val out = decoder.dequeueOutputBuffer(info, 5_000)
            if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                rate = decoder.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                channels = decoder.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else if (out >= 0) {
                idle = 0
                val buffer = decoder.getOutputBuffer(out)!!
                buffer.position(info.offset)
                buffer.limit(info.offset + info.size)
                val samples = buffer.order(ByteOrder.nativeOrder()).asShortBuffer()
                val perWindow = rate * channels * WINDOW_MS / 1000
                while (samples.hasRemaining()) {
                    val v = samples.get() / 32768.0
                    sum += v * v
                    if (++count >= perWindow) {
                        energies.add(sqrt(sum / count).toFloat())
                        sum = 0.0
                        count = 0
                    }
                }
                decoder.releaseOutputBuffer(out, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            } else idle++
        }
        return beatsFrom(energies)
    } finally {
        runCatching { codec?.stop() }
        codec?.release()
        extractor.release()
    }
}

fun beatsFrom(energies: List<Float>): List<Long> {
    if (energies.size < 3) return emptyList()
    val rise = FloatArray(energies.size) { if (it == 0) 0f else maxOf(0f, energies[it] - energies[it - 1]) }
    val beats = ArrayList<Long>()
    val span = 1000 / WINDOW_MS
    var last = -1000L
    for (i in 1 until rise.size - 1) {
        var total = 0f
        val from = maxOf(0, i - span)
        val to = minOf(rise.size, i + span)
        for (j in from until to) total += rise[j]
        val average = total / (to - from)
        val at = i.toLong() * WINDOW_MS
        if (rise[i] > average * 2.2f && rise[i] > 0.015f && rise[i] >= rise[i - 1] && rise[i] >= rise[i + 1] && at - last >= 280) {
            beats.add(at)
            last = at
        }
    }
    return beats
}

/** Beat positions on the video timeline, following the looping of the song. */
fun Project.timelineBeats(songLength: Long): List<Long> {
    val loop = songLength - musicStartMs
    if (music == null || loop < 500) return emptyList()
    val inSong = beats.filter { it >= musicStartMs && it < songLength }.map { it - musicStartMs }
    if (inSong.isEmpty()) return emptyList()
    val out = ArrayList<Long>()
    var base = 0L
    while (base < durationMs && out.size < 2000) {
        for (b in inSong) if (base + b < durationMs) out.add(base + b)
        base += loop
    }
    return out
}

/** Shortens each clip so that every cut lands on a beat; [every] picks one beat out of that many. */
fun Project.cutToBeats(beatTimes: List<Long>, every: Int): Project {
    val marks = beatTimes.filterIndexed { i, _ -> i % every == 0 }
    var at = 0L
    val result = clips.map { clip ->
        val next = marks.lastOrNull { it > at + 250 && it <= at + clip.durationMs }
        val trimmed = if (next == null) clip
        else clip.copy(endMs = (clip.startMs + ((next - at) * clip.speed).toLong()).coerceAtMost(clip.endMs))
        at += trimmed.durationMs
        trimmed
    }
    return copy(clips = result)
}

/** Splits the video on the beats and gives every new piece a transition. */
fun Project.splitOnBeats(beatTimes: List<Long>, every: Int, transition: Transition): Project {
    val marks = beatTimes.filterIndexed { i, _ -> i % every == 0 }
    val result = ArrayList<Clip>()
    var start = 0L
    for (clip in clips) {
        val end = start + clip.durationMs
        var piece = clip
        var from = start
        for (mark in marks) {
            if (mark <= from + 250 || mark >= end - 250) continue
            val cut = piece.startMs + ((mark - from) * piece.speed).toLong()
            result.add(piece.copy(endMs = cut, fadeOutMs = 0))
            piece = piece.copy(id = newId(), startMs = cut, transition = transition, fadeInMs = 0)
            from = mark
        }
        result.add(piece)
        start = end
    }
    return copy(clips = result)
}
