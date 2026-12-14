package com.flashingmotion.app

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.LruCache
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext
import kotlin.math.ceil
import kotlin.math.roundToInt

private val thumbnails = LruCache<String, Bitmap>(240)

@OptIn(ExperimentalCoroutinesApi::class)
private val thumbnailDispatcher = Dispatchers.IO.limitedParallelism(2)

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

@Composable
fun Thumbnail(uri: String?, atMs: Long, modifier: Modifier) {
    val context = LocalContext.current
    val key = "$uri@${atMs / 1000}"
    val bitmap by produceState(thumbnails.get(key), key) {
        if (value == null && uri != null) {
            value = withContext(thumbnailDispatcher) { frame(context, uri, atMs) }?.also { thumbnails.put(key, it) }
        }
    }
    val image = bitmap
    if (image != null) Image(image.asImageBitmap(), null, modifier, contentScale = ContentScale.Crop)
    else Box(modifier.background(Color(0xFF2A2A33)))
}

/**
 * Multi-track timeline with a fixed playhead in the middle: dragging the tracks scrubs the video.
 * Tracks are video, text and music. It always runs left to right.
 */
@Composable
fun Timeline(
    project: Project,
    selected: Int,
    selectedText: String?,
    position: () -> Long,
    dpPerSecond: Float,
    onDragStart: () -> Unit,
    onScrub: (Long) -> Unit,
    onSelectClip: (Int) -> Unit,
    onTrim: (Clip) -> Unit,
    onSelectText: (String) -> Unit,
    onMoveText: (TextItem) -> Unit,
    selectedImage: String?,
    onSelectImage: (String) -> Unit,
    onMoveImage: (ImageItem) -> Unit,
    selectedSound: String?,
    onSelectSound: (String) -> Unit,
    onMoveSound: (SoundItem) -> Unit,
    onMusic: () -> Unit,
    onAdd: () -> Unit,
    beats: List<Long>,
    onTransition: (Int) -> Unit
) {
    val scroll = rememberScrollState()
    val pxPerMs = with(LocalDensity.current) { dpPerSecond.dp.toPx() } / 1000f
    val dragged by scroll.interactionSource.collectIsDraggedAsState()
    var byUser by remember { mutableStateOf(false) }
    val currentPxPerMs by rememberUpdatedState(pxPerMs)
    val scrub by rememberUpdatedState(onScrub)

    LaunchedEffect(dragged, scroll.isScrollInProgress) {
        if (dragged) {
            if (!byUser) onDragStart()
            byUser = true
        } else if (!scroll.isScrollInProgress) byUser = false
    }
    LaunchedEffect(Unit) {
        snapshotFlow { scroll.value }.collect { if (byUser) scrub((it / currentPxPerMs).toLong()) }
    }
    LaunchedEffect(pxPerMs, scroll.maxValue) {
        snapshotFlow { position() }.collect { if (!byUser) scroll.scrollTo((it * pxPerMs).roundToInt()) }
    }

    fun width(ms: Long) = (ms / 1000f * dpPerSecond).dp
    val total = width(project.durationMs)

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        val lanes = (if (project.images.isEmpty()) 0 else 28) + (if (project.sounds.isEmpty()) 0 else 28)
        BoxWithConstraints(Modifier.fillMaxWidth().height((132 + lanes).dp)) {
            val half = maxWidth / 2
            Row(Modifier.fillMaxSize().horizontalScroll(scroll)) {
                Spacer(Modifier.width(half))
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Box(Modifier.height(60.dp)) {
                        Row(Modifier.fillMaxHeight()) {
                            project.clips.forEachIndexed { i, clip ->
                                key(clip.id) {
                                    ClipBlock(clip, i == selected, dpPerSecond, { onSelectClip(i) }, onTrim)
                                }
                            }
                        }
                        // The button between two clips that opens the transitions.
                        for (i in 1 until project.clips.size) {
                            val transition = project.clips[i].transition
                            Box(
                                Modifier.offset(x = width(project.startOf(i)) - 13.dp, y = 17.dp)
                                    .size(26.dp)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(if (transition == Transition.NONE) Color.White else Accent)
                                    .clickable { onTransition(i) },
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    transition.icon, fontSize = 16.sp, fontWeight = FontWeight.Black,
                                    color = if (transition == Transition.NONE) Color.Black else Color.White
                                )
                            }
                        }
                    }
                    if (project.images.isNotEmpty()) {
                        Box(Modifier.width(total).height(24.dp)) {
                            project.images.forEach { item ->
                                key(item.id) {
                                    LaneBlock(
                                        "🖼 صورة", Color(0xFFB8702A), item.startMs, item.endMs - item.startMs,
                                        item.id == selectedImage, dpPerSecond, { onSelectImage(item.id) }
                                    ) { onMoveImage(item.copy(startMs = it, endMs = it + item.endMs - item.startMs)) }
                                }
                            }
                        }
                    }
                    Box(Modifier.width(total).height(28.dp)) {
                        project.texts.forEach { item ->
                            key(item.id) {
                                LaneBlock(
                                    item.text, Color(0xFF7A3FB8), item.startMs, item.endMs - item.startMs,
                                    item.id == selectedText, dpPerSecond, { onSelectText(item.id) }
                                ) { onMoveText(item.copy(startMs = it, endMs = it + item.endMs - item.startMs)) }
                            }
                        }
                    }
                    if (project.sounds.isNotEmpty()) {
                        Box(Modifier.width(total).height(24.dp)) {
                            project.sounds.forEach { item ->
                                key(item.id) {
                                    LaneBlock(
                                        item.name, Color(0xFF2A6FB8), item.startMs, item.durationMs,
                                        item.id == selectedSound, dpPerSecond, { onSelectSound(item.id) }
                                    ) { onMoveSound(item.copy(startMs = it)) }
                                }
                            }
                        }
                    }
                    if (project.clips.isNotEmpty()) {
                        Box(
                            Modifier.width(total).height(28.dp).clip(RoundedCornerShape(6.dp))
                                .background(if (project.music == null) Color(0xFF17171D) else Color(0xFF1F6F5B))
                                .clickable(onClick = onMusic),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            if (beats.isNotEmpty()) {
                                val duration = project.durationMs
                                Canvas(Modifier.fillMaxSize()) {
                                    beats.forEach {
                                        val x = size.width * it / duration
                                        drawLine(Color(0xFFFFE14D), Offset(x, size.height * 0.45f), Offset(x, size.height), 3f)
                                    }
                                }
                            }
                            Text(
                                if (project.music == null) "♫ + موسيقى" else "♫ موسيقى",
                                Modifier.padding(horizontal = 8.dp), fontSize = 11.sp, color = Color.LightGray, maxLines = 1
                            )
                        }
                    }
                }
                Spacer(Modifier.width(half))
            }
            Box(Modifier.align(Alignment.Center).width(2.dp).fillMaxHeight().background(Color.White))
            FilledIconButton(onAdd, Modifier.align(Alignment.TopEnd).padding(end = 8.dp, top = 8.dp)) {
                Icon(Icons.Filled.Add, "إضافة فيديو")
            }
        }
    }
}

@Composable
private fun ClipBlock(clip: Clip, selected: Boolean, dpPerSecond: Float, onSelect: () -> Unit, onTrim: (Clip) -> Unit) {
    val pxPerSourceMs = with(LocalDensity.current) { dpPerSecond.dp.toPx() } / 1000f / clip.speed
    var startDelta by remember(clip) { mutableFloatStateOf(0f) }
    var endDelta by remember(clip) { mutableFloatStateOf(0f) }
    val current by rememberUpdatedState(clip)
    val scale by rememberUpdatedState(pxPerSourceMs)

    fun newStart() = (current.startMs + startDelta).toLong().coerceIn(0L, (current.endMs - 200).coerceAtLeast(0L))
    fun newEnd() = (current.endMs + endDelta).toLong()
        .coerceIn((current.startMs + 200).coerceAtMost(current.sourceMs), current.sourceMs)

    val start = newStart()
    val length = (newEnd() - start) / clip.speed
    val width = (length / 1000f * dpPerSecond).dp
    val count = ceil(width.value / 52f).toInt().coerceIn(1, 30)

    Box(Modifier.width(width).fillMaxHeight().clip(RoundedCornerShape(6.dp)).clickable(onClick = onSelect)) {
        Row(Modifier.fillMaxSize()) {
            repeat(count) { i ->
                Thumbnail(clip.uri, start + ((newEnd() - start) * i / count), Modifier.weight(1f).fillMaxHeight())
            }
        }
        val tags = buildString {
            if (clip.speed != 1f) append("${clip.speed}x ")
            if (clip.transition != Transition.NONE) append("⇄ ")
            if (clip.fx != Fx.NONE) append("✦ ")
            if (clip.keyframes.isNotEmpty()) append("◆")
        }
        if (tags.isNotEmpty()) {
            Text(tags, Modifier.align(Alignment.BottomStart).background(Color(0xAA000000)).padding(horizontal = 6.dp), fontSize = 10.sp)
        }
        Box(Modifier.fillMaxSize().border(if (selected) 2.dp else 0.5.dp, if (selected) Color.White else Color.Black, RoundedCornerShape(6.dp)))
        if (selected) {
            val left = rememberDraggableState { startDelta += it / scale }
            val right = rememberDraggableState { endDelta += it / scale }
            fun commit() = onTrim(current.copy(startMs = newStart(), endMs = newEnd()))
            Handle(Modifier.align(Alignment.CenterStart).draggable(left, Orientation.Horizontal, onDragStopped = { commit() }))
            Handle(Modifier.align(Alignment.CenterEnd).draggable(right, Orientation.Horizontal, onDragStopped = { commit() }))
        }
    }
}

@Composable
private fun Handle(modifier: Modifier) {
    Box(modifier.width(18.dp).fillMaxHeight().background(Color.White), contentAlignment = Alignment.Center) {
        Box(Modifier.width(2.dp).height(20.dp).background(Color.Black))
    }
}

/** A block on one of the upper lanes; drag it sideways to move it in time. */
@Composable
private fun LaneBlock(
    label: String,
    color: Color,
    startMs: Long,
    durationMs: Long,
    selected: Boolean,
    dpPerSecond: Float,
    onSelect: () -> Unit,
    onMoved: (Long) -> Unit
) {
    val pxPerMs = with(LocalDensity.current) { dpPerSecond.dp.toPx() } / 1000f
    var delta by remember(startMs, durationMs) { mutableFloatStateOf(0f) }
    val current by rememberUpdatedState(startMs)
    val moved by rememberUpdatedState(onMoved)
    val scale by rememberUpdatedState(pxPerMs)
    val state = rememberDraggableState { delta += it / scale }
    val start = (startMs + delta).toLong().coerceAtLeast(0L)

    Box(
        Modifier.offset(x = (start / 1000f * dpPerSecond).dp)
            .width((durationMs / 1000f * dpPerSecond).dp)
            .fillMaxHeight()
            .clip(RoundedCornerShape(6.dp))
            .background(color)
            .border(if (selected) 2.dp else 0.dp, if (selected) Color.White else Color.Transparent, RoundedCornerShape(6.dp))
            .clickable(onClick = onSelect)
            .draggable(state, Orientation.Horizontal, onDragStopped = {
                moved((current + delta).toLong().coerceAtLeast(0L))
            }),
        contentAlignment = Alignment.CenterStart
    ) {
        Text(label, Modifier.padding(horizontal = 6.dp), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
