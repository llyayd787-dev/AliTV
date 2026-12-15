package com.flashingmotion.app

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Walks through the screens like a user and keeps a picture of each. */
@RunWith(AndroidJUnit4::class)
class UiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)

    private fun shot(name: String) {
        Thread.sleep(1200)
        device.executeShellCommand("screencap -p /sdcard/shots/$name.png")
    }

    private fun still(color: Int): Clip {
        val latch = CountDownLatch(1)
        var uri: Uri? = null
        instrumentation.runOnMainSync {
            val picture = Bitmap.createBitmap(720, 1280, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
            makeStill(context, picture) {
                uri = it
                latch.countDown()
            }
        }
        assertTrue(latch.await(60, TimeUnit.SECONDS))
        return Clip(uri = uri.toString(), sourceMs = FREEZE_MAX_MS, startMs = 0, endMs = 3000)
    }

    private fun alive(step: String) =
        assertTrue("app gone after $step", device.wait(Until.hasObject(By.pkg(context.packageName)), 5000))

    /** Finds a button on the bottom toolbar, scrolling the bar if needed, and taps it. */
    private fun tool(label: String) {
        var button = device.wait(Until.findObject(By.text(label)), 1500)
        var tries = 0
        while (button == null && tries < 8) {
            // Swipe along the toolbar itself, wherever it is on this screen.
            val y = runCatching { device.findObject(By.text("تعديل"))?.visibleCenter?.y }.getOrNull() ?: (device.displayHeight - 200)
            val (from, to) = if (tries < 4) 150 to device.displayWidth - 150 else device.displayWidth - 150 to 150
            device.swipe(from, y, to, y, 25)
            button = device.wait(Until.findObject(By.text(label)), 800)
            tries++
        }
        assertNotNull("button $label", button)
        button!!.click()
        alive(label)
    }

    @Test
    fun walkThroughTheApp() {
        val store = Store(context)
        store.list().forEach(store::delete)
        store.save(
            Project(
                name = "تجربة", clips = listOf(
                    still(Color.rgb(190, 50, 80)),
                    still(Color.rgb(40, 90, 190)).copy(transition = Transition.DISSOLVE),
                    still(Color.rgb(40, 150, 90))
                ),
                texts = listOf(TextItem(text = "Flashing Motion", startMs = 0, endMs = 3000))
            )
        )
        AppSettings(context).welcomed = false
        context.startActivity(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        )
        assertNotNull(device.wait(Until.findObject(By.text("تم")), 15000))
        shot("01-welcome")
        device.findObject(By.text("تم")).click()
        shot("02-home")

        device.wait(Until.findObject(By.text("تجربة")), 5000)!!.click()
        assertNotNull("editor", device.wait(Until.findObject(By.text("تصدير")), 10000))
        shot("03-editor")

        device.findObject(By.desc("تشغيل")).click()
        Thread.sleep(3500)
        alive("play")
        shot("04-playing")
        device.findObject(By.desc("تشغيل"))?.click()

        val panels = listOf("تعديل", "السرعة", "الحركة", "انتقالات", "الألوان", "مؤثرات", "الصوت", "النص", "صور", "ذكاء", "الأبعاد")
        panels.forEachIndexed { i, label ->
            tool(label)
            shot("%02d-panel".format(i + 5))
        }
        device.pressBack()

        // The + between two clips opens the transitions.
        device.findObject(By.text("+"))?.click()
        Thread.sleep(500)
        device.findObject(By.text("زوم مكبر"))?.click()
        Thread.sleep(1500)
        alive("transition")
        shot("19-transition")
        device.pressBack()

        device.findObject(By.text("تصدير")).click()
        shot("20-export-dialog")
        device.findObjects(By.text("تصدير")).last().click()
        assertNotNull("export finished", device.wait(Until.findObject(By.text("تم ✨")), 90000))
        shot("21-exported")
        device.findObject(By.text("إغلاق")).click()

        device.findObject(By.desc("رجوع")).click()
        alive("back")
        shot("22-home-again")
        device.findObject(By.scrollable(true))?.fling(Direction.DOWN)
    }
}
