package com.sanyapilot.yandexstation_controller

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.hypot

@RunWith(AndroidJUnit4::class)
class LauncherTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun render(layer: Drawable, size: Int): Bitmap {
        val image = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        layer.setBounds(0, 0, size, size)
        layer.draw(Canvas(image))
        return image
    }

    @Test fun adaptiveLayersAreCenteredAndThemeable() {
        for (res in listOf(R.mipmap.ic_launcher, R.mipmap.ic_launcher_round)) {
            val icon = context.getDrawable(res) as AdaptiveIconDrawable
            val foreground = render(icon.foreground, 432)
            val background = render(icon.background, 432)
            assertNotEquals(background.getPixel(90, 90), background.getPixel(342, 342))
            assertEquals(0, Color.alpha(foreground.getPixel(216, 216)))
            var radius = 0.0
            var count = 0
            var xSum = 0.0
            var ySum = 0.0
            for (x in 0 until 432) for (y in 0 until 432) {
                if (Color.alpha(foreground.getPixel(x, y)) < 128) continue
                count++
                xSum += x + 0.5
                ySum += y + 0.5
                radius = maxOf(radius, hypot(x - 215.5, y - 215.5))
            }
            // The ring has r=162.5 and stroke 37. The rounded frame has a
            // centerline perimeter of about 1950 SVG units and stroke 52.
            val expected = (2 * Math.PI * 162.5 * 37 + 1950 * 52) * (432.0 / 1500) * (432.0 / 1500)
            assertEquals(expected, count.toDouble(), expected * 0.03)
            println("pixels=$count center=(${xSum / count}, ${ySum / count}) radius=$radius")
            assertEquals(216.0, xSum / count, 0.5)
            assertEquals(216.0, ySum / count, 0.5)
            assertTrue(radius <= 132.0)
            if (Build.VERSION.SDK_INT >= 33) {
                val mono = requireNotNull(icon.monochrome).mutate()
                mono.setTint(Color.MAGENTA)
                val themed = render(mono, 432)
                var differences = 0
                var painted = 0
                for (x in 0 until 432) for (y in 0 until 432) {
                    val pixel = themed.getPixel(x, y)
                    val alpha = Color.alpha(pixel)
                    if ((Color.alpha(foreground.getPixel(x, y)) >= 128) != (alpha >= 128)) differences++
                    if (alpha == 255) {
                        assertEquals(Color.MAGENTA, pixel)
                        painted++
                    }
                }
                assertEquals(0, Color.alpha(themed.getPixel(216, 216)))
                assertEquals(0, Color.alpha(themed.getPixel(0, 0)))
                println("Themed opaque pixels=$painted, silhouette mismatch=$differences")
                // Compare silhouette coverage separately from antialiasing at edges.
                assertTrue("Painted pixels: $painted", painted > count * 0.8)
                assertTrue("Mask mismatch: $differences of $count", differences < count * 0.02)
            }
        }
    }

    @Test fun loginScreenUsesSingleAction() {
        val screen = com.sanyapilot.yandexstation_controller.login_screen.LoginActivity::class.java
        androidx.test.core.app.ActivityScenario.launch(screen).use { scenario ->
            scenario.onActivity { activity ->
                val action = activity.findViewById<com.google.android.material.button.MaterialButton>(R.id.loginYandexButton)
                assertEquals("Войти через Яндекс ID", action.text.toString())
                assertTrue(action.hasOnClickListeners())
                assertTrue(activity.findViewById<android.view.View>(R.id.githubButton).hasOnClickListeners())
            }
        }
    }

    @Test fun renderArtwork() {
        val icon = context.getDrawable(R.mipmap.ic_launcher) as AdaptiveIconDrawable
        val image = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        for (layer in listOf(icon.background, icon.foreground)) {
            layer.setBounds(-128, -128, 640, 640)
            layer.draw(canvas)
        }
        context.cacheDir.resolve("launcher-preview.png").outputStream().use {
            assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }
}
