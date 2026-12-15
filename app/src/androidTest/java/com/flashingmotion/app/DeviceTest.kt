@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.flashingmotion.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.sin

/** Runs the real export and processing code on a device. */
@RunWith(AndroidJUnit4::class)
class DeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext

    private fun <T> onMain(start: ((T) -> Unit) -> Unit): T {
        val latch = CountDownLatch(1)
        var result: T? = null
        instrumentation.runOnMainSync {
            start {
                result = it
                latch.countDown()
            }
        }
        assertTrue("timed out", latch.await(120, TimeUnit.SECONDS))
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private fun picture(color: Int): Bitmap = Bitmap.createBitmap(640, 640, Bitmap.Config.ARGB_8888).also {
        val canvas = Canvas(it)
        canvas.drawColor(color)
        canvas.drawCircle(320f, 320f, 60f, Paint().apply { this.color = Color.WHITE })
    }

    private fun clip(color: Int, ms: Long = 2000): Clip {
        val uri = onMain<Uri?> { done -> makeStill(context, picture(color), done) }
        assertNotNull("still video", uri)
        return Clip(uri = uri.toString(), sourceMs = FREEZE_MAX_MS, startMs = 0, endMs = ms)
    }

    private fun project(vararg clips: Clip) = Project(name = "test", ratio = Ratio.SQUARE, clips = clips.toList())

    private fun export(project: Project, signature: Boolean = false, options: ExportOptions = ExportOptions(720, 30, 0)): Uri {
        var error = ""
        val uri = onMain<Uri?> { done ->
            Exporter(context).start(project, signature, options, {}, { done(it) }, {
                error = it
                done(null)
            })
        }
        assertNotNull("export failed: $error", uri)
        return uri!!
    }

    private fun duration(uri: Uri) = videoDuration(context, uri)

    /** Colour of a pixel given as fractions of the frame. */
    private fun pixel(uri: Uri, ms: Long, x: Float = 0.15f, y: Float = 0.15f): Int {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(context, uri)
            val frame = r.getFrameAtTime(ms * 1000, MediaMetadataRetriever.OPTION_CLOSEST)!!
            return frame.getPixel((frame.width * x).toInt(), (frame.height * y).toInt())
        } finally {
            r.release()
        }
    }

    private fun assertColor(expected: Int, actual: Int, message: String) {
        val off = abs(Color.red(expected) - Color.red(actual)) + abs(Color.green(expected) - Color.green(actual)) +
            abs(Color.blue(expected) - Color.blue(actual))
        assertTrue("$message: got ${Integer.toHexString(actual)}", off < 110)
    }

    private val red = Color.rgb(200, 30, 30)
    private val blue = Color.rgb(30, 30, 200)
    private val green = Color.rgb(20, 200, 60)

    @Test
    fun exportsTwoClips() {
        val out = export(project(clip(red), clip(blue)), options = ExportOptions())
        assertTrue("duration ${duration(out)}", abs(duration(out) - 4000) < 300)
        assertColor(red, pixel(out, 500), "first clip")
        assertColor(blue, pixel(out, 3000), "second clip")
    }

    @Test
    fun flashAndDissolveShowInTheExport() {
        val a = clip(red)
        val flash = export(project(a, clip(blue).copy(transition = Transition.FLASH_BIG)))
        assertColor(Color.WHITE, pixel(flash, 2010), "flash at the cut")
        val mix = export(project(a, clip(blue).copy(transition = Transition.DISSOLVE, transitionMs = 1000)))
        val middle = pixel(mix, 2500)
        assertTrue("dissolve ${Integer.toHexString(middle)}", Color.red(middle) > 50 && Color.blue(middle) > 50)
    }

    @Test
    fun everyTransitionExports() {
        val a = clip(red, 700)
        val b = clip(blue, 700)
        for (t in Transition.entries) {
            Log.i("DeviceTest", "transition $t")
            export(project(a, b.copy(transition = t)))
        }
    }

    @Test
    fun everyEffectSpeedAndKeyframesExport() {
        val base = clip(red, 800)
        val clips = Fx.entries.map { base.copy(id = newId(), fx = it) } + base.copy(
            id = newId(), speed = 2f,
            keyframes = listOf(Keyframe(0), Keyframe(700, scale = 1.5f, x = 0.2f, rotation = 30f))
        )
        val p = project(*clips.toTypedArray())
        val out = export(p)
        assertTrue("duration ${duration(out)} vs ${p.durationMs}", abs(duration(out) - p.durationMs) < 500)
    }

    @Test
    fun textImageAndSignatureAreDrawn() {
        val overlay = java.io.File(context.filesDir, "overlay.png")
        overlay.outputStream().use { picture(green).compress(Bitmap.CompressFormat.PNG, 100, it) }
        val p = project(clip(red)).copy(
            texts = listOf(TextItem(text = "██████", startMs = 0, endMs = 2000, y = 0.85f, size = 0.12f, color = Color.YELLOW)),
            images = listOf(ImageItem(uri = Uri.fromFile(overlay).toString(), startMs = 0, endMs = 2000, y = 0.2f, scale = 0.3f))
        )
        val out = export(p, signature = true)
        assertColor(green, pixel(out, 1000, 0.4f, 0.2f), "image layer")
        assertColor(Color.YELLOW, pixel(out, 1000, 0.5f, 0.85f), "text layer")
    }

    @Test
    fun colourToolsAndLookExport() {
        val keyed = clip(green).copy(look = Look(chroma = true, backColor = blue))
        assertColor(blue, pixel(export(project(keyed)), 1000), "chroma key")

        val masked = clip(red).copy(look = Look(mask = Mask.CIRCLE, maskSize = 0.5f, backColor = green))
        assertColor(green, pixel(export(project(masked)), 1000), "outside the mask")

        val everything = clip(red).copy(
            filter = Filter.CINEMA, adjust = Adjust(0.1f, 0.2f, 0.3f, 0.2f),
            look = Look(
                glow = 0.5f, blur = 0.5f, split = 0.3f, vignette = 0.4f,
                curves = IDENTITY_CURVES.toMutableList().also { it[2] = 0.6f },
                hsl = ZERO_HSL.toMutableList().also { it[1] = 0.5f }
            )
        )
        export(project(everything))
    }

    private fun tone(): Uri {
        val rate = 44100
        val samples = FloatArray(rate * 3) {
            val t = it % (rate / 2)
            if (t < rate / 20) (sin(it * 0.06) * 0.7).toFloat() else (sin(it * 0.3) * 0.02).toFloat()
        }
        return writeWav(context, samples, rate)
    }

    private fun hasAudio(uri: Uri): Boolean {
        val e = MediaExtractor()
        try {
            e.setDataSource(context, uri, null)
            return (0 until e.trackCount).any { e.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/") }
        } finally {
            e.release()
        }
    }

    @Test
    fun musicSoundsAndFadesExport() {
        val song = tone().toString()
        val p = project(clip(red).copy(fadeInMs = 500, fadeOutMs = 500), clip(blue, 3000)).copy(
            music = song, musicStartMs = 200,
            sounds = listOf(
                SoundItem(uri = SoundEffect.POP.create(context).toString(), name = "pop", startMs = 1200, sourceMs = 150),
                SoundItem(uri = SoundEffect.WHOOSH.create(context).toString(), name = "w", startMs = 0, sourceMs = 600)
            )
        )
        val out = export(p)
        assertTrue("audio track", hasAudio(out))
        assertTrue("duration ${duration(out)}", abs(duration(out) - 5000) < 400)
    }

    @Test
    fun beatsAreDetected() {
        val beats = detectBeats(context, tone().toString())
        assertTrue("beats $beats", beats.size >= 4)
    }

    @Test
    fun freezeReverseStabilizeAndCutout() {
        val c = clip(red, 1500)
        val frozen = onMain<Uri?> { done -> makeFreeze(context, c.uri, 500, done) }
        assertNotNull("freeze", frozen)
        val reversed = makeReverse(context, c.uri, 0, 1000) {}
        assertTrue("reverse ${duration(reversed)}", abs(duration(reversed) - 1000) < 300)
        val steady = stabilize(context, c) {}
        assertTrue("stabilize ${duration(steady)}", abs(duration(steady) - 1500) < 300)
        val cut = removeBackground(context, c, green, null) {}
        assertTrue("cutout ${duration(cut)}", abs(duration(cut) - 1500) < 300)
        // Processed clips must still export with sound-bearing clips around them.
        export(project(c.copy(id = newId(), uri = reversed.toString(), sourceMs = 1000, endMs = 1000), clip(blue, 800)))
    }

    @Test
    fun trackingAndSoundCleaningRun() {
        val p = project(clip(red, 1500))
        val path = trackPoint(context, p, 0, 1000, 0.5f, 0.5f) {}
        assertTrue("path $path", path.size >= 5)
        val (samples, rate) = decodeMono(context, tone().toString(), 500, 2000)
        assertTrue("decoded ${samples.size}", abs(samples.size - rate * 3 / 2) < rate / 5)
        assertTrue(duration(writeWav(context, denoise(samples), rate)) > 1000)
    }

    @Test
    fun projectsSurviveSaving() {
        val store = Store(context)
        val p = Project(
            name = "round trip", ratio = Ratio.PORTRAIT,
            clips = listOf(
                Clip(
                    uri = "file:///a", sourceMs = 5000, startMs = 100, endMs = 4000, speed = 1.5f, filter = Filter.WARM,
                    adjust = Adjust(0.1f), transition = Transition.PUSH, transitionMs = 900, fx = Fx.PULSE,
                    keyframes = listOf(Keyframe(10, 2f)), fadeInMs = 5, look = Look(chroma = true, mask = Mask.BAND)
                )
            ),
            texts = listOf(TextItem(text = "مرحبا", startMs = 1, endMs = 2, path = listOf(TrackPoint(1, 0.2f, 0.3f)))),
            images = listOf(ImageItem(uri = "file:///i", startMs = 1, endMs = 2)),
            sounds = listOf(SoundItem(uri = "file:///s", name = "s", startMs = 3, sourceMs = 100)),
            music = "file:///m", musicStartMs = 50, beats = listOf(1L, 500L)
        )
        store.save(p)
        val back = store.list().first { it.id == p.id }
        assertEquals(p.copy(updated = back.updated), back)
        store.delete(p)
    }

    @Test
    fun previewShaderCompiles() {
        var ready = false
        instrumentation.runOnMainSync { ready = LookPreview(context).ready }
        assertTrue("AGSL shader did not compile", ready)
    }

    @Test
    fun clipsWithRealSoundWork() {
        val source = export(project(clip(red, 3000)).copy(music = tone().toString()))
        val withSound = Clip(uri = source.toString(), sourceMs = duration(source), startMs = 0, endMs = 3000)
        assertTrue("source has sound", hasAudio(source))
        val p = project(
            withSound.copy(speed = 2f, volume = 0.5f, fadeInMs = 300, fadeOutMs = 300),
            clip(blue, 1000), withSound.copy(id = newId(), startMs = 500, endMs = 2500)
        )
        val out = export(p)
        assertTrue("sound kept", hasAudio(out))
        assertTrue("duration ${duration(out)} vs ${p.durationMs}", abs(duration(out) - p.durationMs) < 500)
        val steady = stabilize(context, withSound) {}
        assertTrue("stabilize keeps sound", hasAudio(steady))
        val (samples, _) = decodeMono(context, source.toString(), 0, 2000)
        assertTrue("decoded ${samples.size}", samples.size > 10000)
    }

    @Test
    fun exports4k() {
        val sizes = supportedShortSides(Ratio.WIDE, 30)
        Log.i("DeviceTest", "supported sizes on this device: $sizes")
        // Phones that cannot encode 4K simply do not offer it, so only a supported size must work.
        if (2160 !in sizes) return
        val started = System.currentTimeMillis()
        val out = export(project(clip(red, 1500), clip(blue, 1500).copy(transition = Transition.ZOOM_BIG)).copy(ratio = Ratio.WIDE),
            options = ExportOptions(2160, 30, 1))
        Log.i("DeviceTest", "4K export took ${System.currentTimeMillis() - started} ms")
        val r = MediaMetadataRetriever()
        r.setDataSource(context, out)
        val width = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)!!.toInt()
        val height = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)!!.toInt()
        r.release()
        assertTrue("size ${width}x$height", width == 3840 && height == 2160)
    }

    @Test
    fun iconCanBeSwitched() {
        val settings = AppSettings(context)
        fun enabled(alias: String) = context.packageManager.getComponentEnabledSetting(
            android.content.ComponentName(context.packageName, "${context.packageName}.$alias")
        )
        settings.darkIcon = true
        assertEquals(android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED, enabled("IconDark"))
        assertEquals(android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED, enabled("IconLight"))
        settings.darkIcon = false
        assertEquals(android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED, enabled("IconLight"))
    }
}
