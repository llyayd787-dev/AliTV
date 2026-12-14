@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.flashingmotion.app

import android.content.Intent
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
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
import androidx.compose.ui.platform.LocalView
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
import kotlin.math.abs

fun formatTime(ms: Long): String = "%02d:%02d.%d".format(ms / 60000, ms / 1000 % 60, ms % 1000 / 100)

private fun mediaItem(clip: Clip) = MediaItem.Builder()
    .setUri(Uri.parse(clip.uri))
    .setClippingConfiguration(
        MediaItem.ClippingConfiguration.Builder().setStartPositionMs(clip.startMs).setEndPositionMs(clip.endMs).build()
    )
    .build()

private enum class Panel { NONE, EDIT, SPEED, MOTION, TRANSITION, COLOR, AUDIO, TEXT, RATIO }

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
    var showExport by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<Int?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var exported by remember { mutableStateOf<Uri?>(null) }

    val player = remember { ExoPlayer.Builder(context).build() }
    val musicPlayer = remember { ExoPlayer.Builder(context).build().apply { repeatMode = Player.REPEAT_MODE_ONE } }
    val exporter = remember { Exporter(context) }
    val view = LocalView.current

    val shown = project.copy(
        clips = project.clips.map { if (it.id == draftClip?.id) draftClip!! else it },
        texts = project.texts.map { if (it.id == draftText?.id) draftText!! else it }
    )
    val selected = shown.indexAt(position)
    val clip = shown.clips.getOrNull(selected)
    val text = shown.texts.firstOrNull { it.id == textId }

    DisposableEffect(Unit) {
        onDispose {
            player.release()
            musicPlayer.release()
            exporter.cancel()
            view.keepScreenOn = false
        }
    }

    fun change(next: Project) {
        draftClip = null
        draftText = null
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

    LaunchedEffect(project.music) {
        val music = project.music
        if (music == null) musicPlayer.clearMediaItems()
        else {
            musicPlayer.setMediaItem(MediaItem.fromUri(Uri.parse(music)))
            musicPlayer.prepare()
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
            if (player.playbackState == Player.STATE_ENDED && playing) {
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

    val pickVideos = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        scope.launch {
            val added = withContext(Dispatchers.IO) {
                uris.mapNotNull { uri ->
                    take(uri)
                    val d = videoDuration(context, uri)
                    if (d < 200) null else Clip(uri = uri.toString(), sourceMs = d, startMs = 0, endMs = d)
                }
            }
            change(project.copy(clips = project.clips + added))
            if (added.size < uris.size) message = "تعذر فتح بعض الملفات"
        }
    }
    // Used both for music files and for taking the sound out of a video.
    val pickMusic = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            take(uri)
            change(project.copy(music = uri.toString()))
        }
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
            Text("${formatTime(position)} / ${formatTime(shown.durationMs)}", Modifier.weight(1f), fontSize = 12.sp)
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
            onMusic = { panel = Panel.AUDIO },
            onAdd = { pickVideos.launch(arrayOf("video/*")) }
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

                    Panel.TRANSITION -> clip?.let { c ->
                        Text("انتقال بداية هذا المقطع", fontSize = 12.sp, color = Color.Gray)
                        Chips(Transition.entries, c.transition, { it.label }) {
                            update(c.copy(transition = it))
                            player.pause()
                            seek(project.startOf(selected))
                        }
                        TextButton({
                            change(project.copy(clips = project.clips.mapIndexed { i, other ->
                                if (i == 0) other else other.copy(transition = c.transition)
                            }))
                        }) { Text("تطبيق على كل المقاطع") }
                    }

                    Panel.COLOR -> clip?.let { c ->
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

                    Panel.AUDIO -> {
                        clip?.let { c ->
                            Text("صوت المقطع", fontSize = 12.sp, color = Color.Gray)
                            Knob("المستوى", c.volume, 0f..1f, { draftClip = c.copy(volume = it) }) { commitClip() }
                            Knob("Fade In", c.fadeInMs / 1000f, 0f..3f, { draftClip = c.copy(fadeInMs = (it * 1000).toLong()) }) { commitClip() }
                            Knob("Fade Out", c.fadeOutMs / 1000f, 0f..3f, { draftClip = c.copy(fadeOutMs = (it * 1000).toLong()) }) { commitClip() }
                        }
                        Text("الموسيقى", fontSize = 12.sp, color = Color.Gray)
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button({ pickMusic.launch(arrayOf("audio/*")) }) { Text("ملف صوتي") }
                            OutlinedButton({ pickMusic.launch(arrayOf("video/*")) }) { Text("استخراج من فيديو") }
                            if (project.music != null) TextButton({ change(project.copy(music = null)) }) { Text("إزالة") }
                        }
                        if (project.music != null) {
                            var level by remember(project.musicVolume) { mutableFloatStateOf(project.musicVolume) }
                            Knob("المستوى", level, 0f..1f, { level = it }) { change(project.copy(musicVolume = level)) }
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
            Tool(Icons.Filled.SwapHoriz, "انتقالات", has, panel == Panel.TRANSITION) { open(Panel.TRANSITION) }
            Tool(Icons.Filled.Palette, "الألوان", has, panel == Panel.COLOR) { open(Panel.COLOR) }
            Tool(Icons.Filled.MusicNote, "الصوت", has, panel == Panel.AUDIO) { open(Panel.AUDIO) }
            Tool(Icons.Filled.TextFields, "النص", has, panel == Panel.TEXT) { open(Panel.TEXT) }
            Tool(Icons.Filled.AspectRatio, "الأبعاد", true, panel == Panel.RATIO) { open(Panel.RATIO) }
        }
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
    val ratio = project.ratio.width.toFloat() / project.ratio.height
    val clip = project.clips.getOrNull(project.indexAt(position))
    val frame = frameAt(project, position)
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
                },
                modifier = Modifier.fillMaxSize()
            )
            androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
                if (frame.black > 0f) drawRect(Color.Black, alpha = frame.black)
                if (frame.white > 0f) drawRect(Color.White, alpha = frame.white)
                drawIntoCanvas { drawTexts(it.nativeCanvas, size.width, size.height, project, position, signature) }
            }
        }
    }
}
