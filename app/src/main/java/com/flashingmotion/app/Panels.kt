package com.flashingmotion.app

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun <T> Chips(options: List<T>, current: T?, label: (T) -> String, onPick: (T) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { FilterChip(it == current, { onPick(it) }, { Text(label(it)) }) }
    }
}

/** A labelled slider: [onLive] while dragging, [onDone] when the finger lifts. */
@Composable
fun Knob(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onLive: (Float) -> Unit,
    onDone: () -> Unit
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(72.dp), fontSize = 12.sp, color = Color.LightGray)
        Slider(value, onLive, Modifier.weight(1f).height(36.dp), valueRange = range, onValueChangeFinished = onDone)
        Text("%.2f".format(value), Modifier.width(48.dp).padding(start = 6.dp), fontSize = 11.sp, color = Color.Gray)
    }
}

@Composable
fun Tool(icon: ImageVector, label: String, enabled: Boolean = true, active: Boolean = false, onClick: () -> Unit) {
    val color = when {
        !enabled -> Color.DarkGray
        active -> Accent
        else -> Color.White
    }
    Column(
        Modifier.width(68.dp).clickable(enabled = enabled, onClick = onClick).padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(icon, null, tint = color)
        Text(label, fontSize = 11.sp, color = color, maxLines = 1)
    }
}

@Composable
fun ColorDots(current: Int, onPick: (Int) -> Unit) {
    val colors = listOf(-1, 0xFFFFE14D.toInt(), 0xFFFF9F2E.toInt(), 0xFFFF4DA6.toInt(), 0xFFB15CFF.toInt(),
        0xFF2EC5FF.toInt(), 0xFF4DFF9B.toInt(), 0xFFFF3B3B.toInt(), 0xFF000000.toInt())
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        colors.forEach { c ->
            Box(
                Modifier.size(30.dp).clip(CircleShape).background(Color(c))
                    .border(2.dp, if (current == c) Accent else Color.Gray, CircleShape)
                    .clickable { onPick(c) }
            )
        }
    }
}

@Composable
fun ExportDialog(project: Project, onDismiss: () -> Unit, onExport: (ExportOptions) -> Unit) {
    var options by remember { mutableStateOf(ExportOptions()) }
    val megabytes = (options.bitrate(project.ratio) + 192_000L) * project.durationMs / 1000 / 8 / 1_000_000
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("تصدير الفيديو") },
        text = {
            Column {
                Text("الدقة")
                val sizes = remember(project.ratio, options.fps) { supportedShortSides(project.ratio, options.fps) }
                Chips(sizes, options.shortSide, {
                    when (it) { 1440 -> "2K"; 2160 -> "4K"; else -> "${it}p" }
                }) { options = options.copy(shortSide = it) }
                Text("الإطارات (لا تتجاوز المصدر)")
                Chips(listOf(24, 30, 60), options.fps, { "$it" }) {
                    val keep = options.shortSide.takeIf { side -> side in supportedShortSides(project.ratio, it) } ?: 1080
                    options = options.copy(fps = it, shortSide = keep)
                }
                Text("الجودة")
                Chips(listOf(0, 1, 2), options.quality, { listOf("اقتصادية", "عالية", "قصوى")[it] }) {
                    options = options.copy(quality = it)
                }
                Text(
                    "%.1f Mbps • حوالي %d MB".format(options.bitrate(project.ratio) / 1_000_000f, megabytes),
                    Modifier.padding(top = 8.dp), color = Color.Gray, fontSize = 13.sp
                )
            }
        },
        confirmButton = { Button({ onExport(options) }) { Text("تصدير") } },
        dismissButton = { TextButton(onDismiss) { Text("إلغاء") } }
    )
}
