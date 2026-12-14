package com.flashingmotion.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val CHANNELS = listOf("الكل", "أحمر", "أخضر", "أزرق")
private val CHANNEL_COLORS = listOf(Color.White, Color(0xFFFF5252), Color(0xFF52FF7A), Color(0xFF52A8FF))
private val POINTS = listOf("الظلال", "الغامق", "الوسط", "الفاتح", "الإضاءة")
private val HUES = listOf("أحمر", "أصفر", "أخضر", "سماوي", "أزرق", "بنفسجي")

private fun List<Float>.with(index: Int, value: Float) = toMutableList().also { it[index] = value }

@Composable
fun CurvesPanel(look: Look, live: (Look) -> Unit, set: (Look) -> Unit, done: () -> Unit) {
    var channel by remember { mutableIntStateOf(0) }
    Chips(CHANNELS.indices.toList(), channel, { CHANNELS[it] }) { channel = it }
    Canvas(Modifier.fillMaxWidth().height(90.dp).padding(vertical = 6.dp).background(Color(0xFF101014))) {
        drawLine(Color.DarkGray, Offset(0f, size.height), Offset(size.width, 0f), 2f)
        val points = (0..4).map { Offset(size.width * it / 4f, size.height * (1f - look.curves[channel * 5 + it])) }
        points.zipWithNext().forEach { (a, b) -> drawLine(CHANNEL_COLORS[channel], a, b, 4f) }
        points.forEach { drawCircle(CHANNEL_COLORS[channel], 7f, it) }
    }
    POINTS.forEachIndexed { i, name ->
        val at = channel * 5 + i
        Knob(name, look.curves[at], 0f..1f, { live(look.copy(curves = look.curves.with(at, it))) }, done)
    }
    TextButton({ set(look.copy(curves = IDENTITY_CURVES)) }) { Text("إعادة ضبط المنحنى") }
}

@Composable
fun HslPanel(look: Look, live: (Look) -> Unit, set: (Look) -> Unit, done: () -> Unit) {
    var hue by remember { mutableIntStateOf(0) }
    Chips(HUES.indices.toList(), hue, { HUES[it] }) { hue = it }
    listOf("الصبغة", "التشبع", "الإضاءة").forEachIndexed { i, name ->
        val at = hue * 3 + i
        Knob(name, look.hsl[at], -1f..1f, { live(look.copy(hsl = look.hsl.with(at, it))) }, done)
    }
    TextButton({ set(look.copy(hsl = ZERO_HSL)) }) { Text("إعادة ضبط HSL") }
}

@Composable
fun EffectsPanel(
    look: Look,
    live: (Look) -> Unit,
    set: (Look) -> Unit,
    done: () -> Unit,
    onPickKey: () -> Unit,
    onPickBackground: () -> Unit,
    onPickBlend: () -> Unit
) {
    var tab by remember { mutableIntStateOf(0) }
    val tabs = listOf("Glow وBlur", "Chroma", "قناع", "دمج")
    Chips(tabs.indices.toList(), tab, { tabs[it] }) { tab = it }
    when (tab) {
        0 -> {
            Knob("Glow", look.glow, 0f..1f, { live(look.copy(glow = it)) }, done)
            Knob("Motion Blur", look.blur, 0f..1f, { live(look.copy(blur = it)) }, done)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("ضبابية أفقية (بدل الزوم)", Modifier.weight(1f), fontSize = 13.sp)
                Switch(look.blurSideways, { set(look.copy(blurSideways = it)) })
            }
            Knob("انزياح RGB", look.split, 0f..1f, { live(look.copy(split = it)) }, done)
            Knob("Vignette", look.vignette, 0f..1f, { live(look.copy(vignette = it)) }, done)
        }
        1 -> {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("إزالة الخلفية الملوّنة", Modifier.weight(1f))
                Switch(look.chroma, { set(look.copy(chroma = it)) })
            }
            Text("اللون المراد حذفه", fontSize = 12.sp, color = Color.Gray)
            ColorDots(look.keyColor) { set(look.copy(keyColor = it, chroma = true)) }
            OutlinedButton(onPickKey) { Text("التقط اللون من زاوية اللقطة") }
            Knob("القوة", look.similarity, 0.02f..0.5f, { live(look.copy(similarity = it)) }, done)
            Knob("النعومة", look.smoothness, 0f..0.3f, { live(look.copy(smoothness = it)) }, done)
        }
        2 -> {
            Chips(Mask.entries, look.mask, { it.label }) { set(look.copy(mask = it)) }
            Knob("الحجم", look.maskSize, 0.05f..2f, { live(look.copy(maskSize = it)) }, done)
            Knob("النعومة", look.maskFeather, 0f..0.4f, { live(look.copy(maskFeather = it)) }, done)
            Knob("أفقي", look.maskX, 0f..1f, { live(look.copy(maskX = it)) }, done)
            Knob("عمودي", look.maskY, 0f..1f, { live(look.copy(maskY = it)) }, done)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("عكس القناع", Modifier.weight(1f))
                Switch(look.maskInvert, { set(look.copy(maskInvert = it)) })
            }
        }
        3 -> {
            Text("ادمج صورة (ضوء، ملمس) مع الفيديو", fontSize = 12.sp, color = Color.Gray)
            OutlinedButton(onPickBlend) { Text(if (look.blendImage == null) "اختيار صورة" else "تغيير الصورة") }
            Chips(Blend.entries, look.blend, { it.label }) { set(look.copy(blend = it)) }
            Knob("القوة", look.blendAmount, 0f..1f, { live(look.copy(blendAmount = it)) }, done)
        }
    }
    if (tab == 1 || tab == 2) {
        Text("ما يظهر مكان الجزء المحذوف", fontSize = 12.sp, color = Color.Gray)
        ColorDots(look.backColor) { set(look.copy(backColor = it, backImage = null)) }
        OutlinedButton(onPickBackground) { Text(if (look.backImage == null) "صورة خلفية" else "تغيير صورة الخلفية") }
    }
}
