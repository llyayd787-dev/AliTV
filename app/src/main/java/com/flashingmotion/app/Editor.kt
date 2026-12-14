@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.flashingmotion.app

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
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

fun formatTime(ms: Long): String = "%02d:%02d.%d".format(ms / 60000, ms / 1000 % 60, ms % 1000 / 100)

@Composable
fun Thumbnail(uri: String?, atMs: Long, modifier: Modifier) {
    val context = LocalContext.current
    val bitmap by produceState<Bitmap?>(null, uri, atMs) {
        value = if (uri == null) null else withContext(Dispatchers.IO) { frame(context, uri, atMs) }
    }
    val image = bitmap
    if (image != null) Image(image.asImageBitmap(), null, modifier, contentScale = ContentScale.Crop)
    else Box(modifier.background(Color(0xFF2A2A33)))
}

private fun frame(context: Context, uri: String, atMs: Long): Bitmap? {
    val r = MediaMetadataRetriever()
    return try {
        r.setDataSource(context, Uri.parse(uri))
        r.getScaledFrameAtTime(atMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 160, 160)
    } catch (e: Exception) {
        null
    } finally {
        r.release()
    }
}

private fun mediaItem(clip: Clip) = MediaItem.Builder()
    .setUri(Uri.parse(clip.uri))
    .setClippingConfiguration(
        MediaItem.ClippingConfiguration.Builder().setStartPositionMs(clip.startMs).setEndPositionMs(clip.endMs).build()
    )
    .build()

private enum class Panel { NONE, TRIM, SPEED, VOLUME, FILTER, TEXT, MUSIC, RATIO }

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
    var selected by remember { mutableIntStateOf(0) }
    var panel by remember { mutableStateOf(Panel.NONE) }
    var editingText by remember { mutableStateOf<TextItem?>(null) }
    var progress by remember { mutableStateOf<Int?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var exported by remember { mutableStateOf<Uri?>(null) }

    val player = remember { ExoPlayer.Builder(context).build() }
    val musicPlayer = remember { ExoPlayer.Builder(context).build().apply { repeatMode = Player.REPEAT_MODE_ONE } }
    val exporter = remember { Exporter(context) }
    val view = LocalView.current

    DisposableEffect(Unit) {
        onDispose {
            player.release()
            musicPlayer.release()
            exporter.cancel()
            view.keepScreenOn = false
        }
    }

    fun change(next: Project) {
        if (next == project) return
        undo.add(project)
        if (undo.size > 60) undo.removeAt(0)
        redo.clear()
        project = next
        store.save(next)
    }

    fun seek(ms: Long) {
        if (project.clips.isEmpty()) return
        val t = ms.coerceIn(0L, (project.durationMs - 1).coerceAtLeast(0L))
        val i = project.indexAt(t)
        player.seekTo(i, ((t - project.startOf(i)) * project.clips[i].speed).toLong())
        val length = musicPlayer.duration
        if (length > 0) musicPlayer.seekTo(t % length)
        position = t
    }

    // Reload the playlist only when the cut list itself changes.
    val playlistKey = project.clips.map { listOf(it.uri, it.startMs, it.endMs, it.speed) }
    LaunchedEffect(playlistKey) {
        player.setMediaItems(project.clips.map(::mediaItem))
        player.prepare()
        selected = selected.coerceIn(0, project.clips.lastIndex.coerceAtLeast(0))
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

    // Follow the player and apply the per-clip speed and volume.
    LaunchedEffect(Unit) {
        while (true) {
            val clip = project.clips.getOrNull(player.currentMediaItemIndex)
            if (clip != null) {
                if (player.playbackParameters.speed != clip.speed) player.setPlaybackSpeed(clip.speed)
                player.volume = clip.volume.coerceAtMost(1f)
                musicPlayer.volume = project.musicVolume
                if (player.isPlaying) {
                    position = project.startOf(player.currentMediaItemIndex) + (player.currentPosition / clip.speed).toLong()
                }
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
            val clips = withContext(Dispatchers.IO) {
                uris.mapNotNull { uri ->
                    take(uri)
                    val d = videoDuration(context, uri)
                    if (d < 200) null else Clip(uri = uri.toString(), sourceMs = d, startMs = 0, endMs = d)
                }
            }
            change(project.copy(clips = project.clips + clips))
        }
    }
    val pickMusic = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            take(uri)
            change(project.copy(music = uri.toString()))
        }
    }

    fun update(clip: Clip) = change(project.copy(clips = project.clips.map { if (it.id == clip.id) clip else it }))

    fun split() {
        val i = project.indexAt(position)
        val c = project.clips.getOrNull(i) ?: return
        val at = c.startMs + ((position - project.startOf(i)) * c.speed).toLong()
        if (at - c.startMs < 100 || c.endMs - at < 100) {
            message = "حرّك المؤشر إلى داخل المقطع أولاً"
            return
        }
        val parts = listOf(c.copy(endMs = at), c.copy(id = newId(), startMs = at, flash = false, punch = false))
        change(project.copy(clips = project.clips.take(i) + parts + project.clips.drop(i + 1)))
        selected = i + 1
    }

    fun move(by: Int) {
        val j = selected + by
        if (selected !in project.clips.indices || j !in project.clips.indices) return
        val list = project.clips.toMutableList()
        list.add(j, list.removeAt(selected))
        change(project.copy(clips = list))
        selected = j
    }

    fun export() {
        player.pause()
        view.keepScreenOn = true
        progress = 0
        exporter.start(
            project, settings.signature,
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

    BackHandler { if (panel != Panel.NONE) panel = Panel.NONE else onClose() }

    val clip = project.clips.getOrNull(selected)

    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "رجوع") }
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
            Button(::export, enabled = project.clips.isNotEmpty() && progress == null) { Text("تصدير") }
        }

        Box(Modifier.fillMaxWidth().weight(1f).padding(8.dp), contentAlignment = Alignment.Center) {
            Preview(player, project, position, settings.signature)
        }

        // The timeline always runs left to right.
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton({
                    if (player.playWhenReady) player.pause() else player.play()
                }) { Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, "تشغيل") }
                Slider(
                    value = position.toFloat(),
                    onValueChange = {
                        player.pause()
                        seek(it.toLong())
                        selected = project.indexAt(position).coerceAtLeast(0)
                    },
                    valueRange = 0f..project.durationMs.coerceAtLeast(1L).toFloat(),
                    modifier = Modifier.weight(1f)
                )
                Text(formatTime(position), Modifier.padding(start = 8.dp), fontSize = 12.sp)
            }
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                project.clips.forEachIndexed { i, c ->
                    key(c.id) {
                        Box(
                            Modifier.width((c.durationMs / 1000f * 24).coerceIn(56f, 240f).dp).height(56.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .border(2.dp, if (i == selected) Accent else Color.Transparent, RoundedCornerShape(8.dp))
                                .clickable {
                                    selected = i
                                    seek(project.startOf(i))
                                }
                        ) {
                            Thumbnail(c.uri, c.startMs, Modifier.fillMaxSize())
                            Text(
                                formatTime(c.durationMs) + (if (c.flash) " ⚡" else "") + (if (c.punch) " ◎" else ""),
                                Modifier.align(Alignment.BottomStart).background(Color(0x99000000)).padding(horizontal = 4.dp),
                                fontSize = 10.sp
                            )
                        }
                    }
                }
                FilledTonalIconButton({ pickVideos.launch(arrayOf("video/*")) }) { Icon(Icons.Filled.Add, "إضافة فيديو") }
            }
        }

        when (panel) {
            Panel.TRIM -> clip?.let { c ->
                var range by remember(c.id, c.startMs, c.endMs) { mutableStateOf(c.startMs.toFloat()..c.endMs.toFloat()) }
                Sheet("القص: ${formatTime(range.start.toLong())} — ${formatTime(range.endInclusive.toLong())}") {
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        RangeSlider(
                            value = range,
                            onValueChange = { range = it },
                            valueRange = 0f..c.sourceMs.toFloat(),
                            onValueChangeFinished = {
                                if (range.endInclusive - range.start >= 100) {
                                    update(c.copy(startMs = range.start.toLong(), endMs = range.endInclusive.toLong()))
                                }
                            }
                        )
                    }
                }
            }
            Panel.SPEED -> clip?.let { c ->
                Sheet("السرعة") {
                    Chips(listOf(0.25f, 0.5f, 1f, 1.5f, 2f, 4f), c.speed, { "${it}x" }) { update(c.copy(speed = it)) }
                }
            }
            Panel.VOLUME -> clip?.let { c ->
                Sheet("صوت المقطع") { VolumeSlider(c.id, c.volume) { update(c.copy(volume = it)) } }
            }
            Panel.FILTER -> clip?.let { c ->
                Sheet("الفلتر") {
                    Chips(Filter.entries, c.filter, { it.label }) { update(c.copy(filter = it)) }
                    TextButton({ change(project.copy(clips = project.clips.map { it.copy(filter = c.filter) })) }) {
                        Text("تطبيق على كل المقاطع")
                    }
                }
            }
            Panel.TEXT -> Sheet("النصوص") {
                project.texts.forEach { t ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("${t.text}  (${formatTime(t.startMs)})", Modifier.weight(1f).clickable { editingText = t }, maxLines = 1)
                        IconButton({ change(project.copy(texts = project.texts - t)) }) { Icon(Icons.Filled.Delete, "حذف النص") }
                    }
                }
                Button({ editingText = TextItem(text = "", startMs = position, endMs = position + 3000) }) { Text("إضافة نص هنا") }
            }
            Panel.MUSIC -> Sheet("الموسيقى") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button({ pickMusic.launch(arrayOf("audio/*")) }) { Text(if (project.music == null) "اختيار ملف" else "تغيير") }
                    if (project.music != null) TextButton({ change(project.copy(music = null)) }) { Text("إزالة") }
                }
                if (project.music != null) VolumeSlider("music", project.musicVolume) { change(project.copy(musicVolume = it)) }
            }
            Panel.RATIO -> Sheet("الأبعاد") {
                Chips(Ratio.entries, project.ratio, { it.label }) { change(project.copy(ratio = it)) }
            }
            Panel.NONE -> Unit
        }

        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(bottom = 6.dp)) {
            val has = clip != null
            fun toggle(p: Panel) {
                panel = if (panel == p) Panel.NONE else p
            }
            Tool(Icons.Filled.ContentCut, "تقسيم", has) { split() }
            Tool(Icons.Filled.Straighten, "قص", has) { toggle(Panel.TRIM) }
            Tool(Icons.Filled.FlashOn, "فلاش", has, clip?.flash == true) { clip?.let { update(it.copy(flash = !it.flash)) } }
            Tool(Icons.Filled.CenterFocusStrong, "نبضة زوم", has, clip?.punch == true) { clip?.let { update(it.copy(punch = !it.punch)) } }
            Tool(Icons.Filled.Speed, "السرعة", has) { toggle(Panel.SPEED) }
            Tool(Icons.AutoMirrored.Filled.VolumeUp, "الصوت", has) { toggle(Panel.VOLUME) }
            Tool(Icons.Filled.AutoAwesome, "فلتر", has) { toggle(Panel.FILTER) }
            Tool(Icons.Filled.TextFields, "نص", has) { toggle(Panel.TEXT) }
            Tool(Icons.Filled.MusicNote, "موسيقى", has) { toggle(Panel.MUSIC) }
            Tool(Icons.Filled.AspectRatio, "الأبعاد", true) { toggle(Panel.RATIO) }
            Tool(Icons.AutoMirrored.Filled.ArrowForward, "قدّم", has) { move(-1) }
            Tool(Icons.AutoMirrored.Filled.ArrowBack, "أخّر", has) { move(1) }
            Tool(Icons.Filled.ContentCopy, "تكرار", has) {
                clip?.let {
                    change(project.copy(clips = project.clips.toMutableList().apply { add(selected + 1, it.copy(id = newId())) }))
                }
            }
            Tool(Icons.Filled.Delete, "حذف", has) {
                clip?.let { change(project.copy(clips = project.clips - it)) }
                selected = (selected - 1).coerceAtLeast(0)
                panel = Panel.NONE
            }
        }
    }

    editingText?.let { original ->
        TextEditor(original, onDismiss = { editingText = null }) { t ->
            val exists = project.texts.any { it.id == t.id }
            change(project.copy(texts = if (exists) project.texts.map { if (it.id == t.id) t else it } else project.texts + t))
            editingText = null
        }
    }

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
    val zoom = punchScale(project.punchStarts(), position)
    Box(Modifier.aspectRatio(ratio).clipToBounds().background(Color(0xFF0C0C10))) {
        if (project.clips.isEmpty()) {
            Text("أضف فيديو بزر +", Modifier.align(Alignment.Center), color = Color.Gray)
        } else {
            AndroidView(
                factory = {
                    (LayoutInflater.from(it).inflate(R.layout.player, null) as PlayerView).apply { this.player = player }
                },
                update = { playerView ->
                    val surface = playerView.videoSurfaceView as View
                    val paint = Paint().apply {
                        colorFilter = ColorMatrixColorFilter(ColorMatrix((clip?.filter ?: Filter.NONE).matrix().also { m ->
                            // Android expects offsets in the 0..255 range.
                            for (row in 0..3) m[row * 5 + 4] *= 255f
                        }))
                    }
                    surface.setLayerType(View.LAYER_TYPE_HARDWARE, paint)
                    surface.scaleX = zoom
                    surface.scaleY = zoom
                },
                modifier = Modifier.fillMaxSize()
            )
            androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
                val flash = flashAlpha(project.flashStarts(), position)
                if (flash > 0f) drawRect(Color.White, alpha = flash)
                drawIntoCanvas { canvas ->
                    val w = size.width
                    val h = size.height
                    val native = canvas.nativeCanvas
                    project.texts.filter { position >= it.startMs && position < it.endMs }.forEach { t ->
                        val paint = textPaint(t.color, w * t.size)
                        val layout = android.text.StaticLayout.Builder
                            .obtain(t.text, 0, t.text.length, paint, (w * 0.9f).toInt())
                            .setAlignment(android.text.Layout.Alignment.ALIGN_CENTER)
                            .build()
                        native.save()
                        native.translate(w * 0.05f, h * t.y - layout.height / 2f)
                        layout.draw(native)
                        native.restore()
                    }
                    if (signature) {
                        val paint = textPaint(android.graphics.Color.argb(180, 255, 255, 255), w * 0.032f)
                        native.drawText(SIGNATURE, w - paint.measureText(SIGNATURE) - w * 0.035f, h - w * 0.04f, paint)
                    }
                }
            }
        }
    }
}

@Composable
private fun Sheet(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(8.dp).clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant).padding(12.dp)
    ) {
        Text(title, fontSize = 13.sp, color = Color.Gray)
        content()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun <T> Chips(options: List<T>, current: T, label: (T) -> String, onPick: (T) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { FilterChip(it == current, { onPick(it) }, { Text(label(it)) }) }
    }
}

@Composable
private fun VolumeSlider(id: String, volume: Float, onChange: (Float) -> Unit) {
    var value by remember(id, volume) { mutableFloatStateOf(volume) }
    Slider(value, { value = it }, onValueChangeFinished = { onChange(value) })
}

@Composable
private fun Tool(icon: ImageVector, label: String, enabled: Boolean, active: Boolean = false, onClick: () -> Unit) {
    val color = when {
        !enabled -> Color.DarkGray
        active -> Accent
        else -> Color.White
    }
    Column(
        Modifier.width(68.dp).clickable(enabled = enabled, onClick = onClick).padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(icon, null, tint = color)
        Text(label, fontSize = 11.sp, color = color, maxLines = 1)
    }
}

@Composable
private fun TextEditor(original: TextItem, onDismiss: () -> Unit, onSave: (TextItem) -> Unit) {
    var item by remember(original.id) { mutableStateOf(original) }
    val colors = listOf(-1, 0xFFFFE14D.toInt(), 0xFFB15CFF.toInt(), 0xFF2EC5FF.toInt(), 0xFFFF4DA6.toInt(), 0xFF000000.toInt())
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("النص") },
        text = {
            Column {
                OutlinedTextField(item.text, { item = item.copy(text = it) }, placeholder = { Text("اكتب هنا") })
                Text("الحجم")
                Slider(item.size, { item = item.copy(size = it) }, valueRange = 0.04f..0.16f)
                Text("الموضع (أعلى ← أسفل)")
                Slider(item.y, { item = item.copy(y = it) }, valueRange = 0.1f..0.9f)
                Text("المدة: ${(item.endMs - item.startMs) / 1000f} ث")
                Slider(
                    ((item.endMs - item.startMs) / 1000f),
                    { item = item.copy(endMs = item.startMs + (it * 1000).toLong()) },
                    valueRange = 0.5f..15f
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    colors.forEach { c ->
                        Box(
                            Modifier.size(32.dp).clip(RoundedCornerShape(16.dp)).background(Color(c))
                                .border(2.dp, if (item.color == c) Accent else Color.Gray, RoundedCornerShape(16.dp))
                                .clickable { item = item.copy(color = c) }
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton({ onSave(item) }, enabled = item.text.isNotBlank()) { Text("حفظ") } },
        dismissButton = { TextButton(onDismiss) { Text("إلغاء") } }
    )
}
