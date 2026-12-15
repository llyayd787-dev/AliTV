@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.flashingmotion.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.speech.SpeechRecognizer
import android.view.LayoutInflater
import android.view.View
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.math.abs

fun formatTime(ms: Long): String = "%02d:%02d.%d".format(ms / 60000, ms / 1000 % 60, ms % 1000 / 100)

private fun mediaItem(clip: Clip) = MediaItem.Builder()
    .setUri(Uri.parse(clip.uri))
    .setClippingConfiguration(
        MediaItem.ClippingConfiguration.Builder().setStartPositionMs(clip.startMs).setEndPositionMs(clip.endMs).build()
    )
    .build()

private enum class Panel { NONE, EDIT, SPEED, MOTION, TRANSITION, COLOR, AUDIO, TEXT, LAYERS, LOOK, SMART, RATIO }

private val SPEED_CURVES = listOf(
    "بطل" to listOf(2f, 1.25f, 0.5f, 0.5f, 1.25f, 2f),
    "رصاصة" to listOf(3f, 1f, 0.25f, 0.25f, 1f, 3f),
    "تسارع" to listOf(0.5f, 0.75f, 1f, 1.5f, 2f, 3f),
    "تباطؤ" to listOf(3f, 2f, 1.5f, 1f, 0.75f, 0.5f)
)

private val STICKERS = listOf("🔥", "✨", "❤️", "😂", "😍", "👑", "⚡", "💯", "🎉", "👀", "➡️", "⭐")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Editor(initial: Project, store: Store, settings: AppSettings, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var project by remember { mutableStateOf(initial) }
    val undo = remember { mutableStateListOf<Project>() }
    val redo = remember { mutableStateListOf<Project>() }
    var position by remember { mutableLongStateOf(0L) }
    var playing by remember { mutableStateOf(false) }
    var panel by remember { mutableStateOf(Panel.NONE) }
    var zoom by remember { mutableFloatStateOf(50f) }
    var textId by remember { mutableStateOf<String?>(null) }
    // Unsaved values while a slider is moving, so the preview updates live.
    var draftClip by remember { mutableStateOf<Clip?>(null) }
    var draftText by remember { mutableStateOf<TextItem?>(null) }
    var draftImage by remember { mutableStateOf<ImageItem?>(null) }
    var draftSound by remember { mutableStateOf<SoundItem?>(null) }
    var imageId by remember { mutableStateOf<String?>(null) }
    var soundId by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf<String?>(null) }
    var recordingFrom by remember { mutableStateOf<Long?>(null) }
    var colorTab by remember { mutableIntStateOf(0) }
    var beatStep by remember { mutableIntStateOf(2) }
    var removeColor by remember { mutableIntStateOf(0xFF000000.toInt()) }
    var removeImage by remember { mutableStateOf<String?>(null) }
    var language by remember { mutableStateOf("ar-IQ") }
    var script by remember { mutableStateOf<String?>(null) }
    var transitionId by remember { mutableStateOf<String?>(null) }
    var showExport by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<Int?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var exported by remember { mutableStateOf<Uri?>(null) }

    val player = remember { ExoPlayer.Builder(context).build() }
    val musicPlayer = remember { ExoPlayer.Builder(context).build().apply { repeatMode = Player.REPEAT_MODE_ONE } }
    val exporter = remember { Exporter(context) }
    val recorder = remember { VoiceRecorder(context) }
    val soundPlayers = remember { HashMap<String, Pair<String, ExoPlayer>>() }
    val view = LocalView.current

    val shown = project.copy(
        clips = project.clips.map { if (it.id == draftClip?.id) draftClip!! else it },
        texts = project.texts.map { if (it.id == draftText?.id) draftText!! else it },
        images = project.images.map { if (it.id == draftImage?.id) draftImage!! else it },
        sounds = project.sounds.map { if (it.id == draftSound?.id) draftSound!! else it }
    )
    val image = shown.images.firstOrNull { it.id == imageId }
    val sound = shown.sounds.firstOrNull { it.id == soundId }
    val selected = shown.indexAt(position)
    val clip = shown.clips.getOrNull(selected)
    val text = shown.texts.firstOrNull { it.id == textId }

    val songLength by produceState(0L, project.music) {
        value = project.music?.let { withContext(Dispatchers.IO) { videoDuration(context, Uri.parse(it)) } } ?: 0L
    }
    val beatTimes = remember(shown, songLength) { shown.timelineBeats(songLength) }

    DisposableEffect(Unit) {
        val listener = object : Player.Listener {
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                // Usually a clip whose file was moved or deleted.
                message = "تعذر تشغيل أحد المقاطع. ربما نُقل الملف أو حُذف"
                player.prepare()
            }
        }
        player.addListener(listener)
        onDispose {
            player.release()
            musicPlayer.release()
            exporter.cancel()
            recorder.stop()
            soundPlayers.values.forEach { it.second.release() }
            view.keepScreenOn = false
        }
    }

    fun change(next: Project) {
        draftClip = null
        draftText = null
        draftImage = null
        draftSound = null
        if (next == project) return
        undo.add(project)
        if (undo.size > 60) undo.removeAt(0)
        redo.clear()
        project = next
        store.save(next)
    }

    fun update(c: Clip) = change(project.copy(clips = project.clips.map { if (it.id == c.id) c else it }))
    fun updateText(t: TextItem) = change(project.copy(texts = project.texts.map { if (it.id == t.id) t else it }))
    fun commitClip() { draftClip?.let { update(it) } }
    fun commitText() { draftText?.let { updateText(it) } }
    fun updateImage(v: ImageItem) = change(project.copy(images = project.images.map { if (it.id == v.id) v else it }))
    fun updateSound(v: SoundItem) = change(project.copy(sounds = project.sounds.map { if (it.id == v.id) v else it }))
    fun commitImage() { draftImage?.let { updateImage(it) } }
    fun commitSound() { draftSound?.let { updateSound(it) } }

    fun addSound(uri: Uri, name: String, at: Long) {
        val length = videoDuration(context, uri)
        if (length < 50) {
            message = "تعذر فتح الصوت"
            return
        }
        val item = SoundItem(uri = uri.toString(), name = name, startMs = at, sourceMs = length)
        change(project.copy(sounds = project.sounds + item))
        soundId = item.id
    }

    fun stopRecording() {
        val from = recordingFrom ?: return
        recordingFrom = null
        player.pause()
        val uri = recorder.stop()
        if (uri != null) addSound(uri, "🎙 تعليق", from) else message = "التسجيل قصير جداً"
    }

    fun startRecording() {
        if (recorder.start()) {
            recordingFrom = position
            player.play()
        } else message = "تعذر تشغيل الميكروفون"
    }
    val askMicrophone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) startRecording() else message = "اسمح باستخدام الميكروفون لتسجيل التعليق"
    }

    fun freeze() {
        val i = project.indexAt(position)
        val c = project.clips.getOrNull(i) ?: return
        val at = (c.startMs + ((position - project.startOf(i)) * c.speed).toLong()).coerceIn(c.startMs, c.endMs - 1)
        player.pause()
        busy = "جارٍ تجميد اللقطة…"
        makeFreeze(context, c.uri, at) { uri ->
            busy = null
            val index = project.clips.indexOfFirst { it.id == c.id }
            if (uri == null || index < 0) message = "تعذر تجميد اللقطة"
            else {
                val still = Clip(
                    uri = uri.toString(), sourceMs = FREEZE_MAX_MS, startMs = 0, endMs = 2000,
                    filter = c.filter, adjust = c.adjust
                )
                val parts = when {
                    at - c.startMs < 100 -> listOf(still, c)
                    c.endMs - at < 100 -> listOf(c, still)
                    else -> listOf(
                        c.copy(endMs = at, fadeOutMs = 0), still,
                        c.copy(id = newId(), startMs = at, transition = Transition.NONE, fadeInMs = 0)
                    )
                }
                change(project.copy(clips = project.clips.take(index) + parts + project.clips.drop(index + 1)))
            }
        }
    }

    fun reverse() {
        val c = project.clips.getOrNull(project.indexAt(position)) ?: return
        if (c.endMs - c.startMs > REVERSE_MAX_MS) {
            message = "العكس يدعم مقاطع حتى 10 ثوانٍ. قسّم المقطع أولاً"
            return
        }
        player.pause()
        busy = "جارٍ عكس المقطع…"
        view.keepScreenOn = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val uri = makeReverse(context, c.uri, c.startMs, c.endMs) { busy = "جارٍ عكس المقطع… $it%" }
                    uri to videoDuration(context, uri)
                }
            }
            busy = null
            view.keepScreenOn = false
            result.onSuccess { (uri, length) ->
                val reversed = c.copy(
                    id = newId(), uri = uri.toString(), sourceMs = length, startMs = 0, endMs = length,
                    keyframes = emptyList()
                )
                change(project.copy(clips = project.clips.map { if (it.id == c.id) reversed else it }))
            }.onFailure { message = "تعذر عكس المقطع: ${it.message}" }
        }
    }

    fun seek(ms: Long) {
        if (project.clips.isEmpty()) {
            position = 0
            return
        }
        val t = ms.coerceIn(0L, (project.durationMs - 1).coerceAtLeast(0L))
        val i = project.indexAt(t)
        if (i < player.mediaItemCount) {
            player.seekTo(i, ((t - project.startOf(i)) * project.clips[i].speed).toLong())
        }
        val length = musicPlayer.duration
        if (length > 0) musicPlayer.seekTo(t % length)
        position = t
    }

    // Reload the playlist only when the cut list itself changes.
    val playlistKey = project.clips.map { listOf(it.uri, it.startMs, it.endMs, it.speed) }
    LaunchedEffect(playlistKey) {
        player.setMediaItems(project.clips.map(::mediaItem))
        player.prepare()
        seek(position)
    }

    LaunchedEffect(project.clips) {
        withContext(Dispatchers.IO) {
            project.clips.forEachIndexed { i, c ->
                if (c.transition.fromPrevious && i > 0) lastFrame(context, project.clips[i - 1])
            }
        }
    }

    LaunchedEffect(project.music, project.musicStartMs) {
        val music = project.music
        if (music == null) musicPlayer.clearMediaItems()
        else {
            val from = MediaItem.ClippingConfiguration.Builder().setStartPositionMs(project.musicStartMs).build()
            musicPlayer.setMediaItem(MediaItem.Builder().setUri(Uri.parse(music)).setClippingConfiguration(from).build())
            musicPlayer.prepare()
        }
    }

    // One small player per sound on the timeline.
    LaunchedEffect(project.sounds) {
        val wanted = project.sounds.associateBy { it.id }
        val keys = wanted.mapValues { "${it.value.uri}|${it.value.trimStartMs}|${it.value.trimEndMs}" }
        soundPlayers.keys.filter { soundPlayers[it]?.first != keys[it] }.forEach { soundPlayers.remove(it)?.second?.release() }
        wanted.values.filter { it.id !in soundPlayers }.forEach { s ->
            val range = MediaItem.ClippingConfiguration.Builder()
                .setStartPositionMs(s.trimStartMs).setEndPositionMs(s.trimEndMs).build()
            val p = ExoPlayer.Builder(context).build()
            p.setMediaItem(MediaItem.Builder().setUri(Uri.parse(s.uri)).setClippingConfiguration(range).build())
            p.prepare()
            soundPlayers[s.id] = keys.getValue(s.id) to p
        }
    }

    // Follow the player and apply per-clip speed, volume and fades.
    LaunchedEffect(Unit) {
        while (true) {
            val index = player.currentMediaItemIndex
            val c = project.clips.getOrNull(index)
            if (c != null) {
                if (player.playbackParameters.speed != c.speed) player.setPlaybackSpeed(c.speed)
                if (player.isPlaying) {
                    position = project.startOf(index) + (player.currentPosition / c.speed).toLong()
                }
                val local = position - project.startOf(index)
                player.volume = (c.volume * fadeGain(local, c.durationMs, c.fadeInMs, c.fadeOutMs)).coerceIn(0f, 1f)
                val fade = if (project.musicFade) fadeGain(position, project.durationMs, 800, 1500) else 1f
                musicPlayer.volume = (project.musicVolume * fade).coerceIn(0f, 1f)
            }
            val recording = recordingFrom != null
            if (recording) {
                // Keep the speakers quiet so they are not picked up by the microphone.
                player.volume = 0f
                musicPlayer.volume = 0f
            }
            for (s in project.sounds) {
                val p = soundPlayers[s.id]?.second ?: continue
                val local = position - s.startMs
                if (player.isPlaying && !recording && local >= 0 && local < s.durationMs) {
                    p.volume = s.volume
                    if (!p.playWhenReady || abs(p.currentPosition - local) > 350) p.seekTo(local)
                    p.playWhenReady = true
                } else p.playWhenReady = false
            }
            if (player.playbackState == Player.STATE_ENDED && playing) {
                stopRecording()
                player.pause()
                seek(0)
            }
            playing = player.playWhenReady && player.playbackState != Player.STATE_ENDED
            musicPlayer.playWhenReady = player.isPlaying
            delay(30)
        }
    }

    fun take(uri: Uri) {
        runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    suspend fun photoClip(uri: Uri): Clip? {
        val picture = withContext(Dispatchers.IO) { loadImage(context, uri.toString()) } ?: return null
        val video = suspendCoroutine<Uri?> { continuation -> makeStill(context, picture) { continuation.resume(it) } }
        return video?.let { Clip(uri = it.toString(), sourceMs = FREEZE_MAX_MS, startMs = 0, endMs = 3000) }
    }
    val pickVideos = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        scope.launch {
            val added = ArrayList<Clip>()
            uris.forEachIndexed { i, uri ->
                take(uri)
                busy = "جارٍ الإضافة ${i + 1}/${uris.size}"
                val clip = if (context.contentResolver.getType(uri)?.startsWith("image/") == true) photoClip(uri)
                else withContext(Dispatchers.IO) {
                    val d = videoDuration(context, uri)
                    if (d < 200) null else Clip(uri = uri.toString(), sourceMs = d, startMs = 0, endMs = d)
                }
                if (clip != null) added.add(clip)
            }
            busy = null
            change(project.copy(clips = project.clips + added))
            if (added.size < uris.size) message = "تعذر فتح بعض الملفات"
        }
    }
    // Used both for music files and for taking the sound out of a video.
    val pickMusic = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            take(uri)
            change(project.copy(music = uri.toString(), musicStartMs = 0, beats = emptyList()))
        }
    }

    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            take(uri)
            val item = ImageItem(uri = uri.toString(), startMs = position, endMs = position + 3000)
            change(project.copy(images = project.images + item))
            imageId = item.id
        }
    }
    val pickSound = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            take(uri)
            addSound(uri, "♪ صوت", position)
        }
    }

    fun setLook(change: (Look) -> Look) {
        val c = project.clips.getOrNull(project.indexAt(position)) ?: return
        update(c.copy(look = change(c.look)))
    }
    val pickBackground = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            take(uri)
            setLook { it.copy(backImage = uri.toString()) }
        }
    }
    val pickBlend = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            take(uri)
            setLook { it.copy(blendImage = uri.toString(), blend = if (it.blend == Blend.NONE) Blend.SCREEN else it.blend) }
        }
    }
    fun pickKeyColor() {
        val c = project.clips.getOrNull(project.indexAt(position)) ?: return
        val at = c.startMs + ((position - project.startOf(project.indexAt(position))) * c.speed).toLong()
        scope.launch {
            val color = withContext(Dispatchers.IO) {
                val r = MediaMetadataRetriever()
                runCatching {
                    r.setDataSource(context, Uri.parse(c.uri))
                    val frame = r.getFrameAtTime(at * 1000, MediaMetadataRetriever.OPTION_CLOSEST)!!
                    frame.getPixel(frame.width / 20, frame.height / 20)
                }.also { r.release() }.getOrNull()
            }
            if (color != null) setLook { it.copy(keyColor = color, chroma = true) }
        }
    }

    val pickRemoveImage = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            take(uri)
            removeImage = uri.toString()
        }
    }

    /** Runs a slow job with a progress dialog; [done] is called on the main thread when it succeeds. */
    fun <T> slow(label: String, work: ((Int) -> Unit) -> T, done: (T) -> Unit) {
        player.pause()
        busy = "$label…"
        view.keepScreenOn = true
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { work { busy = "$label… $it%" } } }
            busy = null
            view.keepScreenOn = false
            result.onSuccess(done).onFailure { message = "تعذر إتمام العملية: ${it.message}" }
        }
    }

    /** Replaces the clip under the playhead with a processed copy of it. */
    fun processClip(label: String, work: (Clip, (Int) -> Unit) -> Uri) {
        val c = project.clips.getOrNull(project.indexAt(position)) ?: return
        if (c.endMs - c.startMs > SMART_MAX_MS) {
            message = "هذه الأداة تدعم مقاطع حتى 15 ثانية. قسّم المقطع أولاً"
            return
        }
        slow(label, { progress ->
            val uri = work(c, progress)
            uri to videoDuration(context, uri)
        }) { (uri, length) ->
            val processed = c.copy(
                id = newId(), uri = uri.toString(), sourceMs = length, startMs = 0, endMs = length,
                keyframes = c.keyframes.map { it.copy(at = it.at - c.startMs) }
            )
            change(project.copy(clips = project.clips.map { if (it.id == c.id) processed else it }))
        }
    }

    fun cleanAudio() {
        val i = project.indexAt(position)
        val c = project.clips.getOrNull(i) ?: return
        if (c.speed != 1f) {
            message = "أعد سرعة المقطع إلى 1x قبل تنظيف صوته"
            return
        }
        val at = project.startOf(i)
        slow("جارٍ إزالة الضوضاء", {
            val (samples, rate) = decodeMono(context, c.uri, c.startMs, c.endMs)
            writeWav(context, denoise(samples), rate)
        }) { uri ->
            val length = videoDuration(context, uri)
            val cleaned = SoundItem(uri = uri.toString(), name = "✨ صوت نظيف", startMs = at, sourceMs = length, volume = c.volume)
            change(
                project.copy(
                    clips = project.clips.map { if (it.id == c.id) it.copy(volume = 0f) else it },
                    sounds = project.sounds + cleaned
                )
            )
        }
    }

    /**
     * Finds the speech in the selected sound, or else in the clip under the playhead. Gives [use] the
     * samples, their rate, the speech stretches and a way to turn a sample time into a timeline time.
     */
    fun withSpeech(use: (FloatArray, Int, List<LongRange>, (Long) -> Long) -> Unit) {
        val voice = project.sounds.firstOrNull { it.id == soundId }
        val i = project.indexAt(position)
        val c = project.clips.getOrNull(i) ?: return
        val uri = voice?.uri ?: c.uri
        val from = voice?.trimStartMs ?: c.startMs
        val to = voice?.trimEndMs ?: c.endMs
        val offset = voice?.startMs ?: project.startOf(i)
        val speed = if (voice != null) 1f else c.speed
        if (to - from > 180_000) {
            message = "الحد 3 دقائق للمرة الواحدة"
            return
        }
        slow("جارٍ تحليل الكلام", {
            val (samples, rate) = decodeMono(context, uri, from, to)
            Triple(samples, rate, speechSegments(samples, rate))
        }) { (samples, rate, segments) ->
            if (segments.isEmpty()) message = "لم أعثر على كلام واضح"
            else use(samples, rate, segments) { offset + (it / speed).toLong() }
        }
    }

    fun caption(text: String, from: Long, to: Long) = TextItem(
        text = text, startMs = from, endMs = to.coerceAtLeast(from + 500), y = 0.82f, size = 0.055f, boxed = true
    )

    fun autoCaptions() {
        if (Build.VERSION.SDK_INT < 33 || !SpeechRecognizer.isRecognitionAvailable(context)) {
            message = "الترجمة التلقائية تحتاج أندرويد 13 وخدمة التعرف على الكلام. استخدم (توزيع نص)"
            return
        }
        withSpeech { samples, rate, segments, time ->
            scope.launch {
                val audio = resample(samples, rate, 16000)
                val captions = ArrayList<TextItem>()
                segments.forEachIndexed { n, part ->
                    busy = "جارٍ التعرف على الكلام ${n + 1}/${segments.size}"
                    val a = (part.first * 16).toInt().coerceIn(0, audio.size)
                    val b = (part.last * 16).toInt().coerceIn(a, audio.size)
                    val text = recognize(context, audio.copyOfRange(a, b), language)
                    if (!text.isNullOrBlank()) captions.add(caption(text, time(part.first), time(part.last)))
                }
                busy = null
                if (captions.isEmpty()) message = "لم يتعرف الهاتف على الكلام. جرّب (توزيع نص)"
                else change(project.copy(texts = project.texts + captions))
            }
        }
    }

    /** Spreads typed lines over the speech, giving longer lines more time. */
    fun spreadScript(lines: List<String>) = withSpeech { _, _, segments, time ->
        val spoken = segments.sumOf { it.last - it.first }
        val letters = lines.sumOf { it.length }.coerceAtLeast(1)
        fun moment(at: Long): Long {
            var left = at
            for (part in segments) {
                if (left <= part.last - part.first) return part.first + left
                left -= part.last - part.first
            }
            return segments.last().last
        }
        var used = 0
        val captions = lines.map { line ->
            val from = spoken * used / letters
            used += line.length
            val to = spoken * used / letters
            caption(line, time(moment(from + 1)), time(moment(to)))
        }
        change(project.copy(texts = project.texts + captions))
    }

    fun track(startMs: Long, endMs: Long, x: Float, y: Float, save: (List<TrackPoint>) -> Unit) {
        val snapshot = project
        slow("جارٍ تتبع الحركة", { progress -> trackPoint(context, snapshot, startMs, endMs, x, y, progress) }) { path ->
            if (path.size < 2) message = "ضع المؤشر على مقطع فيديو"
            else save(path)
        }
    }

    val askCaptionPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) autoCaptions() else message = "خدمة التعرف على الكلام تحتاج إذن الميكروفون"
    }

    /** Plays the cut before clip [index] so the chosen transition can be seen. */
    fun previewCut(index: Int, length: Long) {
        seek((project.startOf(index) - length / 2 - 500).coerceAtLeast(0L))
        player.play()
    }

    fun split() {
        val i = project.indexAt(position)
        val c = project.clips.getOrNull(i) ?: return
        val at = c.startMs + ((position - project.startOf(i)) * c.speed).toLong()
        if (at - c.startMs < 100 || c.endMs - at < 100) {
            message = "حرّك المؤشر إلى داخل المقطع أولاً"
            return
        }
        val parts = listOf(
            c.copy(endMs = at, fadeOutMs = 0),
            c.copy(id = newId(), startMs = at, transition = Transition.NONE, fadeInMs = 0)
        )
        change(project.copy(clips = project.clips.take(i) + parts + project.clips.drop(i + 1)))
    }

    fun speedCurve(speeds: List<Float>) {
        val i = project.indexAt(position)
        val c = project.clips.getOrNull(i) ?: return
        val length = c.endMs - c.startMs
        if (length < speeds.size * 200) {
            message = "المقطع قصير جداً لمنحنى السرعة"
            return
        }
        val parts = speeds.mapIndexed { n, speed ->
            c.copy(
                id = newId(),
                startMs = c.startMs + length * n / speeds.size,
                endMs = c.startMs + length * (n + 1) / speeds.size,
                speed = speed,
                transition = if (n == 0) c.transition else Transition.NONE,
                fadeInMs = if (n == 0) c.fadeInMs else 0,
                fadeOutMs = if (n == speeds.lastIndex) c.fadeOutMs else 0
            )
        }
        change(project.copy(clips = project.clips.take(i) + parts + project.clips.drop(i + 1)))
    }

    fun move(by: Int) {
        val i = project.indexAt(position)
        val j = i + by
        if (i !in project.clips.indices || j !in project.clips.indices) return
        val list = project.clips.toMutableList()
        list.add(j, list.removeAt(i))
        val next = project.copy(clips = list)
        change(next)
        position = next.startOf(j)
    }

    fun addText(value: String, size: Float) {
        val t = TextItem(text = value, startMs = position, endMs = position + 3000, size = size, anim = TextAnim.POP)
        change(project.copy(texts = project.texts + t))
        textId = t.id
        panel = Panel.TEXT
    }

    fun export(options: ExportOptions) {
        showExport = false
        player.pause()
        view.keepScreenOn = true
        progress = 0
        exporter.start(
            project, settings.signature, options,
            onProgress = { progress = it },
            onDone = {
                progress = null
                view.keepScreenOn = false
                exported = it
            },
            onFail = {
                progress = null
                view.keepScreenOn = false
                message = "فشل التصدير: $it"
            }
        )
    }

    fun close() {
        commitClip()
        commitText()
        onClose()
    }

    BackHandler {
        if (panel != Panel.NONE) {
            commitText()
            panel = Panel.NONE
        } else close()
    }

    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton({ close() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "رجوع") }
            Text(project.name, Modifier.weight(1f), maxLines = 1)
            IconButton({
                redo.add(project)
                project = undo.removeAt(undo.lastIndex)
                store.save(project)
            }, enabled = undo.isNotEmpty()) { Icon(Icons.AutoMirrored.Filled.Undo, "تراجع") }
            IconButton({
                undo.add(project)
                project = redo.removeAt(redo.lastIndex)
                store.save(project)
            }, enabled = redo.isNotEmpty()) { Icon(Icons.AutoMirrored.Filled.Redo, "إعادة") }
            Button({
                commitText()
                showExport = true
            }, enabled = project.clips.isNotEmpty() && progress == null) { Text("تصدير") }
        }

        Box(Modifier.fillMaxWidth().weight(1f).padding(6.dp), contentAlignment = Alignment.Center) {
            Preview(player, shown, position, settings.signature)
        }

        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton({ if (player.playWhenReady) player.pause() else player.play() }) {
                Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, "تشغيل")
            }
            // Times always read left to right.
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Text("${formatTime(position)} / ${formatTime(shown.durationMs)}", Modifier.weight(1f), fontSize = 12.sp)
            }
            if (recordingFrom != null) {
                Button({ stopRecording() }, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE5383B))) {
                    Text("■ إيقاف التسجيل")
                }
            }
            IconButton({ split() }, enabled = clip != null) { Icon(Icons.Filled.ContentCut, "تقسيم") }
            IconButton({ zoom = (zoom / 1.6f).coerceAtLeast(8f) }) { Icon(Icons.Filled.ZoomOut, "تصغير الخط الزمني") }
            IconButton({ zoom = (zoom * 1.6f).coerceAtMost(220f) }) { Icon(Icons.Filled.ZoomIn, "تكبير الخط الزمني") }
        }

        Timeline(
            project = shown,
            selected = selected,
            selectedText = textId,
            position = { position },
            dpPerSecond = zoom,
            onDragStart = { player.pause() },
            onScrub = { seek(it) },
            onSelectClip = {
                if (it != selected) seek(project.startOf(it))
                if (panel == Panel.NONE || panel == Panel.TEXT) panel = Panel.EDIT
            },
            onTrim = { update(it) },
            onSelectText = { id ->
                commitText()
                textId = id
                panel = Panel.TEXT
                project.texts.firstOrNull { it.id == id }?.let { seek(it.startMs + TEXT_ANIM_MS) }
            },
            onMoveText = { updateText(it) },
            selectedImage = imageId,
            onSelectImage = { id ->
                imageId = id
                panel = Panel.LAYERS
                project.images.firstOrNull { it.id == id }?.let { seek(it.startMs) }
            },
            onMoveImage = { updateImage(it) },
            selectedSound = soundId,
            onSelectSound = {
                soundId = it
                panel = Panel.AUDIO
            },
            onMoveSound = { updateSound(it) },
            onMusic = { panel = Panel.AUDIO },
            onAdd = { pickVideos.launch(arrayOf("video/*", "image/*")) },
            beats = beatTimes,
            onTransition = {
                commitText()
                player.pause()
                transitionId = project.clips.getOrNull(it)?.id
                panel = Panel.TRANSITION
                seek(project.startOf(it))
            }
        )

        if (panel != Panel.NONE) {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 220.dp).padding(horizontal = 8.dp, vertical = 4.dp)
                    .clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surfaceVariant)
                    .verticalScroll(rememberScrollState()).padding(10.dp)
            ) {
                when (panel) {
                    Panel.EDIT -> Row(Modifier.horizontalScroll(rememberScrollState())) {
                        val has = clip != null
                        Tool(Icons.Filled.ContentCut, "تقسيم", has) { split() }
                        Tool(Icons.AutoMirrored.Filled.ArrowForward, "قدّم", has) { move(-1) }
                        Tool(Icons.AutoMirrored.Filled.ArrowBack, "أخّر", has) { move(1) }
                        Tool(Icons.Filled.ContentCopy, "تكرار", has) {
                            clip?.let {
                                val list = project.clips.toMutableList()
                                list.add(selected + 1, it.copy(id = newId()))
                                change(project.copy(clips = list))
                            }
                        }
                        Tool(Icons.Filled.AcUnit, "تجميد", has) { freeze() }
                        Tool(Icons.Filled.FastRewind, "عكس", has) { reverse() }
                        Tool(Icons.Filled.Delete, "حذف", has) {
                            clip?.let { change(project.copy(clips = project.clips.filter { c -> c.id != it.id })) }
                        }
                    }

                    Panel.SPEED -> clip?.let { c ->
                        Text("سرعة ثابتة", fontSize = 12.sp, color = Color.Gray)
                        Chips(listOf(0.25f, 0.5f, 1f, 1.5f, 2f, 4f), c.speed, { "${it}x" }) { update(c.copy(speed = it)) }
                        Text("منحنى السرعة (Speed Ramp)", fontSize = 12.sp, color = Color.Gray)
                        Chips(SPEED_CURVES, null, { it.first }) { speedCurve(it.second) }
                    }

                    Panel.MOTION -> clip?.let { c ->
                        Text("مؤثرات", fontSize = 12.sp, color = Color.Gray)
                        Chips(Fx.entries, c.fx, { it.label }) { update(c.copy(fx = it)) }
                        val at = c.startMs + ((position - shown.startOf(selected)) * c.speed).toLong()
                        val now = keyframeAt(c.keyframes, at)
                        val here = c.keyframes.firstOrNull { abs(it.at - at) < 120 }
                        fun edit(key: Keyframe) {
                            player.pause()
                            val others = c.keyframes.filter { it != here }
                            draftClip = c.copy(keyframes = (others + key.copy(at = here?.at ?: at)).sortedBy { it.at })
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Keyframes: ${c.keyframes.size}", Modifier.weight(1f))
                            TextButton({
                                player.pause()
                                val keys = if (here != null) c.keyframes - here else (c.keyframes + now).sortedBy { it.at }
                                update(c.copy(keyframes = keys))
                            }) { Text(if (here != null) "◇ حذف النقطة" else "◆ أضف نقطة هنا") }
                        }
                        Knob("التكبير", now.scale, 0.3f..3f, { edit(now.copy(scale = it)) }) { commitClip() }
                        Knob("أفقي", now.x, -1f..1f, { edit(now.copy(x = it)) }) { commitClip() }
                        Knob("عمودي", now.y, -1f..1f, { edit(now.copy(y = it)) }) { commitClip() }
                        Knob("الدوران", now.rotation, -180f..180f, { edit(now.copy(rotation = it)) }) { commitClip() }
                        Text("للتحريك: ضع نقطة، حرّك المؤشر، ثم غيّر القيم.", fontSize = 12.sp, color = Color.Gray)
                    }

                    Panel.TRANSITION -> {
                        val index = shown.clips.indexOfFirst { it.id == transitionId }
                        if (index < 1) Text("أضف مقطعين ثم اضغط زر + بينهما", color = Color.Gray)
                        else {
                            val c = shown.clips[index]
                            Text("الانتقال بين المقطع $index و ${index + 1}", fontSize = 12.sp, color = Color.Gray)
                            Transition.entries.chunked(4).forEach { row ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    row.forEach { t ->
                                        Column(
                                            Modifier.weight(1f).padding(vertical = 3.dp).clip(RoundedCornerShape(10.dp))
                                                .background(if (c.transition == t) Accent else Color(0xFF2A2A33))
                                                .clickable {
                                                    update(c.copy(transition = t))
                                                    previewCut(index, c.transitionMs)
                                                }
                                                .padding(vertical = 8.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally
                                        ) {
                                            Text(if (t == Transition.NONE) "✕" else t.icon, fontSize = 20.sp)
                                            Text(t.label, fontSize = 10.sp, maxLines = 1)
                                        }
                                    }
                                }
                            }
                            Knob("المدة (ث)", c.transitionMs / 1000f, 0.2f..1.5f, {
                                draftClip = c.copy(transitionMs = (it * 1000).toLong())
                            }) {
                                commitClip()
                                previewCut(index, c.transitionMs)
                            }
                            TextButton({
                                change(project.copy(clips = project.clips.mapIndexed { i, other ->
                                    if (i == 0) other else other.copy(transition = c.transition, transitionMs = c.transitionMs)
                                }))
                            }) { Text("تطبيق على كل الفواصل") }
                        }
                    }

                    Panel.COLOR -> clip?.let { c ->
                        val tabs = listOf("أساسي", "HSL", "Curves")
                        Chips(tabs.indices.toList(), colorTab, { tabs[it] }) { colorTab = it }
                        if (colorTab == 1) HslPanel(c.look, { draftClip = c.copy(look = it) }, { update(c.copy(look = it)) }) { commitClip() }
                        if (colorTab == 2) CurvesPanel(c.look, { draftClip = c.copy(look = it) }, { update(c.copy(look = it)) }) { commitClip() }
                        if (colorTab != 0) {
                            TextButton({
                                change(project.copy(clips = project.clips.map {
                                    it.copy(look = it.look.copy(curves = c.look.curves, hsl = c.look.hsl))
                                }))
                            }) { Text("تطبيق على الكل") }
                        } else {
                        Chips(Filter.entries, c.filter, { it.label }) { update(c.copy(filter = it)) }
                        val a = c.adjust
                        Knob("السطوع", a.brightness, -1f..1f, { draftClip = c.copy(adjust = a.copy(brightness = it)) }) { commitClip() }
                        Knob("التباين", a.contrast, -1f..1f, { draftClip = c.copy(adjust = a.copy(contrast = it)) }) { commitClip() }
                        Knob("التشبع", a.saturation, -1f..1f, { draftClip = c.copy(adjust = a.copy(saturation = it)) }) { commitClip() }
                        Knob("الحرارة", a.temperature, -1f..1f, { draftClip = c.copy(adjust = a.copy(temperature = it)) }) { commitClip() }
                        Row {
                            TextButton({ update(c.copy(filter = Filter.NONE, adjust = Adjust())) }) { Text("إعادة ضبط") }
                            TextButton({
                                change(project.copy(clips = project.clips.map { it.copy(filter = c.filter, adjust = c.adjust) }))
                            }) { Text("تطبيق على الكل") }
                        }
                        }
                    }

                    Panel.AUDIO -> {
                        clip?.let { c ->
                            Text("صوت المقطع", fontSize = 12.sp, color = Color.Gray)
                            Knob("المستوى", c.volume, 0f..1f, { draftClip = c.copy(volume = it) }) { commitClip() }
                            Knob("Fade In", c.fadeInMs / 1000f, 0f..3f, { draftClip = c.copy(fadeInMs = (it * 1000).toLong()) }) { commitClip() }
                            Knob("Fade Out", c.fadeOutMs / 1000f, 0f..3f, { draftClip = c.copy(fadeOutMs = (it * 1000).toLong()) }) { commitClip() }
                        }
                        Text("تعليق صوتي ومؤثرات (تُضاف عند المؤشر)", fontSize = 12.sp, color = Color.Gray)
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button({
                                if (recordingFrom != null) stopRecording()
                                else if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startRecording()
                                else askMicrophone.launch(Manifest.permission.RECORD_AUDIO)
                            }) { Text(if (recordingFrom == null) "🎙 تسجيل" else "■ إيقاف") }
                            OutlinedButton({ pickSound.launch(arrayOf("audio/*")) }) { Text("ملف صوتي") }
                        }
                        Chips(SoundEffect.entries, null, { it.label }) { addSound(it.create(context), it.label, position) }
                        sound?.let { s ->
                            Text("المحدد: ${s.name}", fontSize = 12.sp, color = Accent)
                            Knob("المستوى", s.volume, 0f..1f, { draftSound = s.copy(volume = it) }) { commitSound() }
                            val length = s.sourceMs / 1000f
                            Knob("البداية", s.trimStartMs / 1000f, 0f..length, {
                                draftSound = s.copy(trimStartMs = (it * 1000).toLong().coerceIn(0L, (s.trimEndMs - 100).coerceAtLeast(0L)))
                            }) { commitSound() }
                            Knob("النهاية", s.trimEndMs / 1000f, 0f..length, {
                                draftSound = s.copy(trimEndMs = (it * 1000).toLong().coerceIn((s.trimStartMs + 100).coerceAtMost(s.sourceMs), s.sourceMs))
                            }) { commitSound() }
                            Row {
                                TextButton({
                                    val at = position - s.startMs
                                    if (at < 100 || s.durationMs - at < 100) message = "ضع المؤشر داخل الصوت"
                                    else {
                                        val cut = s.trimStartMs + at
                                        val second = s.copy(id = newId(), startMs = position, trimStartMs = cut)
                                        change(project.copy(sounds = project.sounds.flatMap {
                                            if (it.id == s.id) listOf(s.copy(trimEndMs = cut), second) else listOf(it)
                                        }))
                                    }
                                }) { Text("تقسيم عند المؤشر") }
                                TextButton({
                                    change(project.copy(sounds = project.sounds.filter { it.id != s.id }))
                                }) { Text("حذف", color = Color(0xFFFF6B6B)) }
                            }
                        }
                        Text("الموسيقى", fontSize = 12.sp, color = Color.Gray)
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button({ pickMusic.launch(arrayOf("audio/*")) }) { Text("ملف صوتي") }
                            OutlinedButton({ pickMusic.launch(arrayOf("video/*")) }) { Text("استخراج من فيديو") }
                            if (project.music != null) TextButton({ change(project.copy(music = null, musicStartMs = 0, beats = emptyList())) }) { Text("إزالة") }
                        }
                        if (project.music != null) {
                            var level by remember(project.musicVolume) { mutableFloatStateOf(project.musicVolume) }
                            Knob("المستوى", level, 0f..1f, { level = it }) { change(project.copy(musicVolume = level)) }
                            if (songLength > 1000) {
                                var from by remember(project.musicStartMs) { mutableFloatStateOf(project.musicStartMs / 1000f) }
                                Knob("تبدأ من (ث)", from, 0f..(songLength - 500) / 1000f, { from = it }) {
                                    change(project.copy(musicStartMs = (from * 1000).toLong()))
                                }
                            }
                            Text("Beat Sync", fontSize = 12.sp, color = Color.Gray)
                            OutlinedButton({
                                val song = project.music ?: return@OutlinedButton
                                player.pause()
                                busy = "جارٍ تحليل الإيقاع…"
                                scope.launch {
                                    val found = withContext(Dispatchers.IO) { runCatching { detectBeats(context, song) } }
                                    busy = null
                                    val beats = found.getOrDefault(emptyList())
                                    if (beats.isEmpty()) message = "لم أعثر على إيقاع واضح في هذا الملف"
                                    else change(project.copy(beats = beats))
                                }
                            }) { Text(if (project.beats.isEmpty()) "كشف الإيقاع" else "الإيقاعات: ${beatTimes.size} • إعادة الكشف") }
                            if (beatTimes.isNotEmpty()) {
                                Chips(listOf(1, 2, 4, 8), beatStep, { "كل $it" }) { beatStep = it }
                                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button({ change(project.cutToBeats(beatTimes, beatStep)) }) { Text("قص المقاطع على الإيقاع") }
                                    Button({ change(project.splitOnBeats(beatTimes, beatStep, Transition.FLASH)) }) { Text("⚡ فلاش") }
                                    Button({ change(project.splitOnBeats(beatTimes, beatStep, Transition.ZOOM)) }) { Text("◎ زوم") }
                                }
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("تلاشي البداية والنهاية", Modifier.weight(1f))
                                Switch(project.musicFade, { change(project.copy(musicFade = it)) })
                            }
                        }
                    }

                    Panel.TEXT -> {
                        Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                            Button({ addText("نص جديد", 0.08f) }) { Text("+ نص") }
                            STICKERS.forEach { s -> TextButton({ addText(s, 0.16f) }) { Text(s, fontSize = 22.sp) } }
                        }
                        if (text != null) {
                            OutlinedTextField(text.text, { draftText = text.copy(text = it) }, Modifier.fillMaxWidth())
                            Row {
                                TextButton({ commitText() }) { Text("حفظ") }
                                TextButton({
                                    draftText = null
                                    change(project.copy(texts = project.texts.filter { it.id != text.id }))
                                    textId = null
                                }) { Text("حذف", color = Color(0xFFFF6B6B)) }
                            }
                            Chips(TextAnim.entries, text.anim, { it.label }) {
                                updateText(text.copy(anim = it))
                                seek(text.startMs)
                                player.play()
                            }
                            Chips(FONT_NAMES.indices.toList(), text.font, { FONT_NAMES[it] }) { updateText(text.copy(font = it)) }
                            Text("تتبع الحركة: ضع النص فوق الشيء ثم اضغط تتبع", fontSize = 12.sp, color = Color.Gray)
                            Row {
                                OutlinedButton({
                                    commitText()
                                    track(text.startMs, text.endMs, text.x, text.y) { updateText(text.copy(path = it)) }
                                }) { Text("◎ تتبع") }
                                if (text.path.isNotEmpty()) TextButton({ updateText(text.copy(path = emptyList())) }) { Text("إلغاء التتبع") }
                            }
                            ColorDots(text.color) { updateText(text.copy(color = it)) }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("خلفية", Modifier.weight(1f))
                                Switch(text.boxed, { updateText(text.copy(boxed = it)) })
                            }
                            Knob("الحجم", text.size, 0.03f..0.3f, { draftText = text.copy(size = it) }) { commitText() }
                            Knob("أفقي", text.x, 0f..1f, { draftText = text.copy(x = it) }) { commitText() }
                            Knob("عمودي", text.y, 0f..1f, { draftText = text.copy(y = it) }) { commitText() }
                            Knob("المدة (ث)", (text.endMs - text.startMs) / 1000f, 0.5f..30f, {
                                draftText = text.copy(endMs = text.startMs + (it * 1000).toLong())
                            }) { commitText() }
                        }
                    }

                    Panel.LAYERS -> {
                        Button({ pickImage.launch(arrayOf("image/*")) }) { Text("+ صورة فوق الفيديو") }
                        image?.let { v ->
                            Knob("الحجم", v.scale, 0.05f..1.5f, { draftImage = v.copy(scale = it) }) { commitImage() }
                            Knob("أفقي", v.x, 0f..1f, { draftImage = v.copy(x = it) }) { commitImage() }
                            Knob("عمودي", v.y, 0f..1f, { draftImage = v.copy(y = it) }) { commitImage() }
                            Knob("الدوران", v.rotation, -180f..180f, { draftImage = v.copy(rotation = it) }) { commitImage() }
                            Knob("الشفافية", v.alpha, 0.05f..1f, { draftImage = v.copy(alpha = it) }) { commitImage() }
                            Knob("المدة (ث)", (v.endMs - v.startMs) / 1000f, 0.5f..30f, {
                                draftImage = v.copy(endMs = v.startMs + (it * 1000).toLong())
                            }) { commitImage() }
                            Row {
                                OutlinedButton({
                                    track(v.startMs, v.endMs, v.x, v.y) { updateImage(v.copy(path = it)) }
                                }) { Text("◎ تتبع الحركة") }
                                if (v.path.isNotEmpty()) TextButton({ updateImage(v.copy(path = emptyList())) }) { Text("إلغاء التتبع") }
                            }
                            TextButton({ change(project.copy(images = project.images.filter { it.id != v.id })) }) {
                                Text("حذف الصورة", color = Color(0xFFFF6B6B))
                            }
                        }
                    }

                    Panel.LOOK -> clip?.let { c ->
                        if (Build.VERSION.SDK_INT < 33) {
                            Text("المعاينة الحية لهذه المؤثرات تحتاج أندرويد 13، لكنها تظهر في التصدير.", fontSize = 12.sp, color = Color.Gray)
                        }
                        EffectsPanel(
                            c.look,
                            live = { draftClip = c.copy(look = it) },
                            set = { update(c.copy(look = it)) },
                            done = { commitClip() },
                            onPickKey = { pickKeyColor() },
                            onPickBackground = { pickBackground.launch(arrayOf("image/*")) },
                            onPickBlend = { pickBlend.launch(arrayOf("image/*")) }
                        )
                        TextButton({
                            change(project.copy(clips = project.clips.map { it.copy(look = c.look) }))
                        }) { Text("تطبيق كل المؤثرات على كل المقاطع") }
                    }

                    Panel.SMART -> {
                        Text("إزالة الخلفية (للأشخاص، مقطع حتى 15 ث)", fontSize = 12.sp, color = Color.Gray)
                        ColorDots(removeColor) {
                            removeColor = it
                            removeImage = null
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton({ pickRemoveImage.launch(arrayOf("image/*")) }) {
                                Text(if (removeImage == null) "صورة خلفية" else "✓ صورة")
                            }
                            Button({
                                processClip("جارٍ إزالة الخلفية") { c, progress ->
                                    removeBackground(context, c, removeColor, removeImage, progress)
                                }
                            }) { Text("إزالة الخلفية") }
                        }
                        Text("الصورة والصوت", fontSize = 12.sp, color = Color.Gray)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button({
                                processClip("جارٍ تثبيت الفيديو") { c, progress -> stabilize(context, c, progress) }
                            }) { Text("تثبيت الاهتزاز") }
                            Button({ cleanAudio() }) { Text("إزالة الضوضاء") }
                        }
                        Text(
                            if (sound != null) "الترجمة من الصوت المحدد: ${sound.name}" else "الترجمة من صوت المقطع الحالي",
                            fontSize = 12.sp, color = Color.Gray
                        )
                        Chips(listOf("ar-IQ", "ar-SA", "en-US"), language, {
                            when (it) { "ar-IQ" -> "عراقي"; "ar-SA" -> "عربي"; else -> "English" }
                        }) { language = it }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button({
                                if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) autoCaptions()
                                else askCaptionPermission.launch(Manifest.permission.RECORD_AUDIO)
                            }) { Text("ترجمة تلقائية") }
                            OutlinedButton({ script = "" }) { Text("توزيع نص") }
                        }
                    }

                    Panel.RATIO -> Chips(Ratio.entries, project.ratio, { it.label }) { change(project.copy(ratio = it)) }
                    Panel.NONE -> Unit
                }
            }
        }

        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(bottom = 4.dp)) {
            fun open(p: Panel) {
                commitText()
                panel = if (panel == p) Panel.NONE else p
            }
            val has = clip != null
            Tool(Icons.Filled.Edit, "تعديل", has, panel == Panel.EDIT) { open(Panel.EDIT) }
            Tool(Icons.Filled.Speed, "السرعة", has, panel == Panel.SPEED) { open(Panel.SPEED) }
            Tool(Icons.Filled.Animation, "الحركة", has, panel == Panel.MOTION) { open(Panel.MOTION) }
            Tool(Icons.Filled.SwapHoriz, "انتقالات", has, panel == Panel.TRANSITION) {
                transitionId = project.clips.getOrNull(selected.coerceAtLeast(1))?.id
                open(Panel.TRANSITION)
            }
            Tool(Icons.Filled.Palette, "الألوان", has, panel == Panel.COLOR) { open(Panel.COLOR) }
            Tool(Icons.Filled.AutoFixHigh, "مؤثرات", has, panel == Panel.LOOK) { open(Panel.LOOK) }
            Tool(Icons.Filled.MusicNote, "الصوت", has, panel == Panel.AUDIO) { open(Panel.AUDIO) }
            Tool(Icons.Filled.TextFields, "النص", has, panel == Panel.TEXT) { open(Panel.TEXT) }
            Tool(Icons.Filled.Image, "صور", has, panel == Panel.LAYERS) { open(Panel.LAYERS) }
            Tool(Icons.Filled.Psychology, "ذكاء", has, panel == Panel.SMART) { open(Panel.SMART) }
            Tool(Icons.Filled.AspectRatio, "الأبعاد", true, panel == Panel.RATIO) { open(Panel.RATIO) }
        }
    }

    script?.let { value ->
        AlertDialog(
            onDismissRequest = { script = null },
            title = { Text("اكتب كلامك، كل سطر ترجمة") },
            text = { OutlinedTextField(value, { script = it }, Modifier.fillMaxWidth().heightIn(min = 140.dp, max = 260.dp)) },
            confirmButton = {
                TextButton({
                    val lines = value.lines().map { it.trim() }.filter { it.isNotEmpty() }
                    script = null
                    if (lines.isNotEmpty()) spreadScript(lines)
                }) { Text("توزيع على الكلام") }
            },
            dismissButton = { TextButton({ script = null }) { Text("إلغاء") } }
        )
    }

    busy?.let {
        AlertDialog(
            onDismissRequest = {},
            title = { Text(it) },
            text = { LinearProgressIndicator(Modifier.fillMaxWidth()) },
            confirmButton = {}
        )
    }

    if (showExport) ExportDialog(project, { showExport = false }) { export(it) }

    progress?.let { p ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text("جارٍ التصدير… $p%") },
            text = { LinearProgressIndicator(progress = { p / 100f }, modifier = Modifier.fillMaxWidth()) },
            confirmButton = {
                TextButton({
                    exporter.cancel()
                    progress = null
                    view.keepScreenOn = false
                }) { Text("إلغاء") }
            }
        )
    }

    exported?.let { uri ->
        AlertDialog(
            onDismissRequest = { exported = null },
            title = { Text("تم ✨") },
            text = { Text("حُفظ الفيديو في Movies/Flashing Motion") },
            confirmButton = {
                TextButton({
                    val share = Intent(Intent.ACTION_SEND).setType("video/mp4").putExtra(Intent.EXTRA_STREAM, uri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    context.startActivity(Intent.createChooser(share, "مشاركة"))
                    exported = null
                }) { Text("مشاركة") }
            },
            dismissButton = { TextButton({ exported = null }) { Text("إغلاق") } }
        )
    }

    message?.let {
        AlertDialog(
            onDismissRequest = { message = null },
            text = { Text(it) },
            confirmButton = { TextButton({ message = null }) { Text("حسناً") } }
        )
    }
}

@Composable
private fun Preview(player: ExoPlayer, project: Project, position: Long, signature: Boolean) {
    val context = LocalContext.current
    val ratio = project.ratio.width.toFloat() / project.ratio.height
    val clip = project.clips.getOrNull(project.indexAt(position))
    val frame = frameAt(project, position)
    val looks = remember { if (Build.VERSION.SDK_INT >= 33) LookPreview(context) else null }
    Box(Modifier.aspectRatio(ratio).clipToBounds().background(Color.Black)) {
        if (project.clips.isEmpty()) {
            Text("أضف فيديو بزر +", Modifier.align(Alignment.Center), color = Color.Gray)
        } else {
            AndroidView(
                factory = {
                    (LayoutInflater.from(it).inflate(R.layout.player, null) as PlayerView).apply { this.player = player }
                },
                update = { playerView ->
                    val surface = playerView.videoSurfaceView as View
                    val matrix = if (clip == null) Filter.NONE.matrix() else colorMatrix(clip)
                    // Android expects offsets in the 0..255 range.
                    for (row in 0..3) matrix[row * 5 + 4] *= 255f
                    val paint = Paint().apply { colorFilter = ColorMatrixColorFilter(ColorMatrix(matrix)) }
                    surface.setLayerType(View.LAYER_TYPE_HARDWARE, paint)
                    surface.scaleX = frame.scale
                    surface.scaleY = frame.scale
                    surface.rotation = frame.rotation
                    surface.translationX = frame.x * playerView.width
                    surface.translationY = frame.y * playerView.height
                    if (Build.VERSION.SDK_INT >= 33) looks?.apply(surface, playerView, clip?.look)
                },
                modifier = Modifier.fillMaxSize()
            )
            androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
                if (frame.black > 0f) drawRect(Color.Black, alpha = frame.black)
                if (frame.white > 0f) drawRect(Color.White, alpha = frame.white)
                drawIntoCanvas { drawLayers(context, it.nativeCanvas, size.width, size.height, project, position, signature) }
            }
        }
    }
}
