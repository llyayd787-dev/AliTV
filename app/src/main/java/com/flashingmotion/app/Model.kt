package com.flashingmotion.app

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

fun newId(): String = UUID.randomUUID().toString()

/** Colour filter shared by the preview and the export, so both look the same. */
enum class Filter(val label: String, val saturation: Float, val contrast: Float, val r: Float, val g: Float, val b: Float) {
    NONE("الأصلي", 1f, 1f, 1f, 1f, 1f),
    FLASH("فلاش", 1.35f, 1.18f, 1.04f, 1.0f, 1.08f),
    WARM("دافئ", 1.1f, 1.05f, 1.12f, 1.02f, 0.88f),
    COOL("بارد", 1.05f, 1.05f, 0.9f, 1.0f, 1.15f),
    CINEMA("سينما", 0.8f, 1.22f, 1.05f, 0.98f, 0.95f),
    MONO("أبيض وأسود", 0f, 1.15f, 1f, 1f, 1f);

    /** Row-major 4x5 matrix with offsets in the 0..1 range. */
    fun matrix(): FloatArray {
        val lr = 0.2126f
        val lg = 0.7152f
        val lb = 0.0722f
        val s = saturation
        val offset = (1f - contrast) / 2f
        fun row(gain: Float, a: Float, b2: Float, c: Float) =
            floatArrayOf(a * contrast * gain, b2 * contrast * gain, c * contrast * gain, 0f, offset)
        return row(r, lr * (1 - s) + s, lg * (1 - s), lb * (1 - s)) +
            row(g, lr * (1 - s), lg * (1 - s) + s, lb * (1 - s)) +
            row(b, lr * (1 - s), lg * (1 - s), lb * (1 - s) + s) +
            floatArrayOf(0f, 0f, 0f, 1f, 0f)
    }
}

enum class Ratio(val label: String, val width: Int, val height: Int) {
    VERTICAL("9:16", 1080, 1920),
    WIDE("16:9", 1920, 1080),
    SQUARE("1:1", 1080, 1080),
    PORTRAIT("4:5", 1080, 1350)
}

/**
 * How one clip turns into the next. [black] and [white] say which solid layer it needs;
 * [fromPrevious] ones keep the last picture of the outgoing clip on screen while the new one arrives.
 */
enum class Transition(
    val label: String,
    val icon: String,
    val black: Boolean = false,
    val white: Boolean = false,
    val fromPrevious: Boolean = false
) {
    NONE("بدون", "+"),
    ZOOM("زوم", "⊕"),
    ZOOM_BIG("زوم مكبر", "◉"),
    ZOOM_OUT("زوم للخارج", "⊖"),
    FLASH("فلاش", "⚡", white = true),
    FLASH_BIG("فلاش مكبر", "✺", white = true),
    FADE("تلاشي لأسود", "◐", black = true),
    DISSOLVE("مزج", "◍", fromPrevious = true),
    SLIDE("انزلاق", "➜"),
    PUSH("دفع", "⇆", fromPrevious = true),
    UP("صعود", "⇧", fromPrevious = true),
    WIPE("مسح", "▐", fromPrevious = true),
    CIRCLE("دائرة", "○", fromPrevious = true),
    SPIN("دوران", "↻"),
    SHAKE("ضربة", "≋", white = true),
    GLITCH("Glitch", "▚", white = true)
}

enum class Fx(val label: String) {
    NONE("بدون"), SHAKE("اهتزاز"), PULSE("نبض"), GLITCH("Glitch"), KENBURNS("زوم بطيء")
}

enum class TextAnim(val label: String) { NONE("ثابت"), FADE("تلاشي"), POP("قفزة"), SLIDE("صعود") }

/** Manual colour grading on top of the filter; every value is -1..1 and 0 means unchanged. */
data class Adjust(
    val brightness: Float = 0f,
    val contrast: Float = 0f,
    val saturation: Float = 0f,
    val temperature: Float = 0f
)

enum class Mask(val label: String) { NONE("بدون"), CIRCLE("دائرة"), SQUARE("مربع"), LINE("خط"), BAND("شريط") }

enum class Blend(val label: String) {
    NONE("بدون"), NORMAL("عادي"), MULTIPLY("ضرب"), SCREEN("Screen"), OVERLAY("Overlay"), ADD("إضافة")
}

private val FLAT_CURVE = listOf(0f, 0.25f, 0.5f, 0.75f, 1f)
val IDENTITY_CURVES: List<Float> = FLAT_CURVE + FLAT_CURVE + FLAT_CURVE + FLAT_CURVE
val ZERO_HSL: List<Float> = List(18) { 0f }

/** GPU effects of one clip; the default changes nothing. */
data class Look(
    val chroma: Boolean = false,
    val keyColor: Int = 0xFF00C040.toInt(),
    val similarity: Float = 0.15f,
    val smoothness: Float = 0.08f,
    val backColor: Int = 0xFF000000.toInt(),
    val backImage: String? = null,
    val mask: Mask = Mask.NONE,
    val maskSize: Float = 0.8f,
    val maskFeather: Float = 0.03f,
    val maskInvert: Boolean = false,
    val maskX: Float = 0.5f,
    val maskY: Float = 0.5f,
    val glow: Float = 0f,
    val blur: Float = 0f,
    val blurSideways: Boolean = false,
    val split: Float = 0f,
    val vignette: Float = 0f,
    val blend: Blend = Blend.NONE,
    val blendImage: String? = null,
    val blendAmount: Float = 0.7f,
    /** Five points each for all, red, green and blue. */
    val curves: List<Float> = IDENTITY_CURVES,
    /** Hue, saturation and lightness shift for six colour ranges. */
    val hsl: List<Float> = ZERO_HSL
) {
    val active: Boolean
        get() = chroma || mask != Mask.NONE || glow > 0f || blur > 0f || split > 0f || vignette > 0f ||
            (blend != Blend.NONE && blendImage != null) || curves != IDENTITY_CURVES || hsl != ZERO_HSL
}

/** A point of the animation curve. [at] is measured in source time so trimming and splitting keep it in place. */
data class Keyframe(val at: Long, val scale: Float = 1f, val x: Float = 0f, val y: Float = 0f, val rotation: Float = 0f)

data class Clip(
    val id: String = newId(),
    val uri: String,
    val sourceMs: Long,
    val startMs: Long,
    val endMs: Long,
    val speed: Float = 1f,
    val volume: Float = 1f,
    val filter: Filter = Filter.NONE,
    val adjust: Adjust = Adjust(),
    /** Transition into this clip. */
    val transition: Transition = Transition.NONE,
    val fx: Fx = Fx.NONE,
    val keyframes: List<Keyframe> = emptyList(),
    val fadeInMs: Long = 0,
    val fadeOutMs: Long = 0,
    val look: Look = Look(),
    val transitionMs: Long = 600
) {
    /** Duration on the timeline, after speed. */
    val durationMs: Long get() = ((endMs - startMs) / speed).toLong().coerceAtLeast(1L)
}

/** Where a tracked layer is, [t] milliseconds after it appears. */
data class TrackPoint(val t: Long, val x: Float, val y: Float)

fun positionAt(path: List<TrackPoint>, t: Long, x: Float, y: Float): Pair<Float, Float> {
    if (path.isEmpty()) return x to y
    val next = path.indexOfFirst { it.t >= t }
    if (next == 0) return path[0].x to path[0].y
    if (next < 0) return path.last().x to path.last().y
    val a = path[next - 1]
    val b = path[next]
    val k = (t - a.t).toFloat() / (b.t - a.t).coerceAtLeast(1)
    return a.x + (b.x - a.x) * k to a.y + (b.y - a.y) * k
}

data class TextItem(
    val id: String = newId(),
    val text: String,
    val startMs: Long,
    val endMs: Long,
    /** Vertical position, 0 = top, 1 = bottom. */
    val y: Float = 0.75f,
    /** Text size as a fraction of the frame width. */
    val size: Float = 0.08f,
    val color: Int = -1,
    val x: Float = 0.5f,
    val font: Int = 0,
    val boxed: Boolean = false,
    val anim: TextAnim = TextAnim.NONE,
    val path: List<TrackPoint> = emptyList()
)

/** A picture layered over the video. [scale] is its width as a fraction of the frame width. */
data class ImageItem(
    val id: String = newId(),
    val uri: String,
    val startMs: Long,
    val endMs: Long,
    val x: Float = 0.5f,
    val y: Float = 0.4f,
    val scale: Float = 0.5f,
    val rotation: Float = 0f,
    val alpha: Float = 1f,
    val path: List<TrackPoint> = emptyList()
)

/** A sound effect, voice-over or extra audio file placed on the timeline. */
data class SoundItem(
    val id: String = newId(),
    val uri: String,
    val name: String,
    val startMs: Long,
    val sourceMs: Long,
    val trimStartMs: Long = 0,
    val trimEndMs: Long = sourceMs,
    val volume: Float = 1f
) {
    val durationMs: Long get() = (trimEndMs - trimStartMs).coerceAtLeast(1L)
}

data class Project(
    val id: String = newId(),
    val name: String,
    val updated: Long = System.currentTimeMillis(),
    val ratio: Ratio = Ratio.VERTICAL,
    val clips: List<Clip> = emptyList(),
    val texts: List<TextItem> = emptyList(),
    val music: String? = null,
    val musicVolume: Float = 0.8f,
    val musicFade: Boolean = true,
    /** Where playback of the song begins. */
    val musicStartMs: Long = 0,
    val images: List<ImageItem> = emptyList(),
    val sounds: List<SoundItem> = emptyList(),
    /** Beat positions inside the song, in milliseconds. */
    val beats: List<Long> = emptyList()
) {
    val durationMs: Long get() = clips.sumOf { it.durationMs }

    fun startOf(index: Int): Long = clips.take(index).sumOf { it.durationMs }

    fun indexAt(ms: Long): Int {
        var end = 0L
        clips.forEachIndexed { i, c ->
            end += c.durationMs
            if (ms < end) return i
        }
        return clips.lastIndex
    }
}

private fun Look.toJson() = JSONObject()
    .put("chroma", chroma).put("keyColor", keyColor).put("similarity", similarity.toDouble())
    .put("smoothness", smoothness.toDouble()).put("backColor", backColor).put("backImage", backImage ?: "")
    .put("mask", mask.name).put("maskSize", maskSize.toDouble()).put("maskFeather", maskFeather.toDouble())
    .put("maskInvert", maskInvert).put("maskX", maskX.toDouble()).put("maskY", maskY.toDouble())
    .put("glow", glow.toDouble()).put("blur", blur.toDouble()).put("blurSideways", blurSideways)
    .put("split", split.toDouble()).put("vignette", vignette.toDouble()).put("blend", blend.name)
    .put("blendImage", blendImage ?: "").put("blendAmount", blendAmount.toDouble())
    .put("curves", JSONArray(curves.map { it.toDouble() })).put("hsl", JSONArray(hsl.map { it.toDouble() }))

private fun JSONArray.floats(): List<Float> = (0 until length()).map { getDouble(it).toFloat() }

private fun lookFrom(o: JSONObject?): Look = if (o == null) Look() else Look(
    o.optBoolean("chroma"), o.optInt("keyColor"), o.float("similarity"), o.float("smoothness"), o.optInt("backColor"),
    o.optString("backImage").ifEmpty { null }, Mask.valueOf(o.getString("mask")), o.float("maskSize"),
    o.float("maskFeather"), o.optBoolean("maskInvert"), o.float("maskX"), o.float("maskY"), o.float("glow"),
    o.float("blur"), o.optBoolean("blurSideways"), o.float("split"), o.float("vignette"),
    Blend.valueOf(o.getString("blend")), o.optString("blendImage").ifEmpty { null }, o.float("blendAmount"),
    o.getJSONArray("curves").floats(), o.getJSONArray("hsl").floats()
)

private fun Clip.toJson() = JSONObject()
    .put("transitionMs", transitionMs)
    .put("look", look.toJson())
    .put("id", id).put("uri", uri).put("source", sourceMs).put("start", startMs).put("end", endMs)
    .put("speed", speed.toDouble()).put("volume", volume.toDouble()).put("filter", filter.name)
    .put("brightness", adjust.brightness.toDouble()).put("contrast", adjust.contrast.toDouble())
    .put("saturation", adjust.saturation.toDouble()).put("temperature", adjust.temperature.toDouble())
    .put("transition", transition.name).put("fx", fx.name).put("fadeIn", fadeInMs).put("fadeOut", fadeOutMs)
    .put("keyframes", JSONArray(keyframes.map {
        JSONObject().put("at", it.at).put("scale", it.scale.toDouble()).put("x", it.x.toDouble())
            .put("y", it.y.toDouble()).put("rotation", it.rotation.toDouble())
    }))

private fun JSONObject.float(name: String, default: Float = 0f) = optDouble(name, default.toDouble()).toFloat()

private fun clipFrom(o: JSONObject) = Clip(
    id = o.getString("id"), uri = o.getString("uri"), sourceMs = o.getLong("source"),
    startMs = o.getLong("start"), endMs = o.getLong("end"),
    speed = o.float("speed", 1f), volume = o.float("volume", 1f), filter = Filter.valueOf(o.getString("filter")),
    adjust = Adjust(o.float("brightness"), o.float("contrast"), o.float("saturation"), o.float("temperature")),
    // Projects from the first version stored "flash" and "punch" switches.
    transition = when {
        o.has("transition") -> Transition.valueOf(o.getString("transition"))
        o.optBoolean("flash") -> Transition.FLASH
        o.optBoolean("punch") -> Transition.ZOOM
        else -> Transition.NONE
    },
    fx = Fx.valueOf(o.optString("fx", "NONE")),
    keyframes = (o.optJSONArray("keyframes") ?: JSONArray()).mapObjects {
        Keyframe(it.getLong("at"), it.float("scale", 1f), it.float("x"), it.float("y"), it.float("rotation"))
    },
    fadeInMs = o.optLong("fadeIn"), fadeOutMs = o.optLong("fadeOut"),
    look = lookFrom(o.optJSONObject("look")),
    transitionMs = o.optLong("transitionMs", 600)
)

private fun pathToJson(path: List<TrackPoint>) =
    JSONArray(path.map { JSONObject().put("t", it.t).put("x", it.x.toDouble()).put("y", it.y.toDouble()) })

private fun pathFrom(a: JSONArray?) = (a ?: JSONArray()).mapObjects { TrackPoint(it.getLong("t"), it.float("x"), it.float("y")) }

private fun TextItem.toJson() = JSONObject()
    .put("path", pathToJson(path))
    .put("id", id).put("text", text).put("start", startMs).put("end", endMs)
    .put("y", y.toDouble()).put("size", size.toDouble()).put("color", color)
    .put("x", x.toDouble()).put("font", font).put("boxed", boxed).put("anim", anim.name)

private fun textFrom(o: JSONObject) = TextItem(
    o.getString("id"), o.getString("text"), o.getLong("start"), o.getLong("end"),
    o.float("y", 0.75f), o.float("size", 0.08f), o.getInt("color"),
    o.float("x", 0.5f), o.optInt("font"), o.optBoolean("boxed"), TextAnim.valueOf(o.optString("anim", "NONE")), pathFrom(o.optJSONArray("path"))
)

private fun ImageItem.toJson() = JSONObject()
    .put("path", pathToJson(path))
    .put("id", id).put("uri", uri).put("start", startMs).put("end", endMs).put("x", x.toDouble()).put("y", y.toDouble())
    .put("scale", scale.toDouble()).put("rotation", rotation.toDouble()).put("alpha", alpha.toDouble())

private fun imageFrom(o: JSONObject) = ImageItem(
    o.getString("id"), o.getString("uri"), o.getLong("start"), o.getLong("end"), o.float("x", 0.5f),
    o.float("y", 0.4f), o.float("scale", 0.5f), o.float("rotation"), o.float("alpha", 1f), pathFrom(o.optJSONArray("path"))
)

private fun SoundItem.toJson() = JSONObject()
    .put("id", id).put("uri", uri).put("name", name).put("start", startMs).put("source", sourceMs)
    .put("trimStart", trimStartMs).put("trimEnd", trimEndMs).put("volume", volume.toDouble())

private fun soundFrom(o: JSONObject) = SoundItem(
    o.getString("id"), o.getString("uri"), o.getString("name"), o.getLong("start"), o.getLong("source"),
    o.getLong("trimStart"), o.getLong("trimEnd"), o.float("volume", 1f)
)

private fun <T> JSONArray.mapObjects(f: (JSONObject) -> T): List<T> = (0 until length()).map { f(getJSONObject(it)) }

class Store(private val context: Context) {
    private val dir = File(context.filesDir, "projects").apply { mkdirs() }

    fun list(): List<Project> = dir.listFiles { f -> f.extension == "json" }.orEmpty()
        .mapNotNull { runCatching { read(it) }.getOrNull() }
        .sortedByDescending { it.updated }

    private fun read(file: File): Project {
        val o = JSONObject(file.readText())
        return Project(
            o.getString("id"), o.getString("name"), o.getLong("updated"), Ratio.valueOf(o.getString("ratio")),
            o.getJSONArray("clips").mapObjects(::clipFrom), o.getJSONArray("texts").mapObjects(::textFrom),
            o.optString("music").ifEmpty { null }, o.optDouble("musicVolume", 0.8).toFloat(), o.optBoolean("musicFade", true), o.optLong("musicStart"),
            (o.optJSONArray("images") ?: JSONArray()).mapObjects(::imageFrom),
            (o.optJSONArray("sounds") ?: JSONArray()).mapObjects(::soundFrom),
            (o.optJSONArray("beats") ?: JSONArray()).let { a -> (0 until a.length()).map { a.getLong(it) } }
        )
    }

    fun save(p: Project) {
        val o = JSONObject()
            .put("id", p.id).put("name", p.name).put("updated", System.currentTimeMillis()).put("ratio", p.ratio.name)
            .put("clips", JSONArray(p.clips.map { it.toJson() })).put("texts", JSONArray(p.texts.map { it.toJson() }))
            .put("music", p.music ?: "").put("musicVolume", p.musicVolume.toDouble()).put("musicFade", p.musicFade).put("musicStart", p.musicStartMs)
            .put("beats", JSONArray(p.beats)).put("images", JSONArray(p.images.map { it.toJson() })).put("sounds", JSONArray(p.sounds.map { it.toJson() }))
        val tmp = File(dir, "${p.id}.tmp")
        tmp.writeText(o.toString())
        tmp.renameTo(File(dir, "${p.id}.json"))
    }

    fun duplicate(p: Project) = save(p.copy(id = newId(), name = "${p.name} (نسخة)"))

    fun delete(p: Project) {
        File(dir, "${p.id}.json").delete()
    }
}

class AppSettings(private val context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var darkIcon: Boolean
        get() = prefs.getBoolean("darkIcon", false)
        set(value) {
            prefs.edit().putBoolean("darkIcon", value).apply()
            fun toggle(name: String, on: Boolean) = context.packageManager.setComponentEnabledSetting(
                ComponentName(context.packageName, "${context.packageName}.$name"),
                if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP
            )
            // Enable the new alias first so the launcher always has one entry.
            toggle(if (value) "IconDark" else "IconLight", true)
            toggle(if (value) "IconLight" else "IconDark", false)
        }

    /** Whether exported videos carry the app signature. */
    var signature: Boolean
        get() = prefs.getBoolean("signature", true)
        set(value) = prefs.edit().putBoolean("signature", value).apply()

    var welcomed: Boolean
        get() = prefs.getBoolean("welcomed", false)
        set(value) = prefs.edit().putBoolean("welcomed", value).apply()
}

fun videoDuration(context: Context, uri: Uri): Long {
    val r = MediaMetadataRetriever()
    return try {
        r.setDataSource(context, uri)
        r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L
    } catch (e: Exception) {
        0L
    } finally {
        r.release()
    }
}
