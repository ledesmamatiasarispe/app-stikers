package com.stickerbot.app

import android.view.View
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Abre el editor de pistas como si viniera del editor simple, reproduce, marca de oído y graba la pantalla. */
@RunWith(AndroidJUnit4::class)
class TracksUiTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext
    private val work = File(ctx.cacheDir, "prueba-ui").apply { deleteRecursively(); mkdirs() }
    private fun asset(name: String) = File(work, name).also { f -> ins.context.assets.open(name).use { i -> f.outputStream().use { i.copyTo(it) } } }

    private fun texts(a: TracksActivity): List<String> {
        val out = ArrayList<String>()
        fun walk(v: View) {
            (v as? TextView)?.text?.toString()?.takeIf { it.isNotBlank() }?.let { out.add(it) }
            v.contentDescription?.toString()?.let { out.add(it) }
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(a.window.decorView); return out
    }

    private fun click(s: ActivityScenario<TracksActivity>, text: String) = s.onActivity { a ->
        val found = ArrayList<View>()
        a.window.decorView.findViewsWithText(found, text, View.FIND_VIEWS_WITH_TEXT)
        assertTrue("No encontré «$text»", found.isNotEmpty())
        found.first().performClick()
    }

    @Test fun abreReproduceYMarca() {
        val intent = TracksActivity.intentFrom(ctx, asset("video.mp4"), false, 1000, 4000,
            ownSound = true, sound = asset("audio.m4a"), soundStart = 0, repeat = false)
        ActivityScenario.launch<TracksActivity>(intent).use { s ->
            Thread.sleep(4000)
            var all = emptyList<String>()
            s.onActivity { all = texts(it) }
            android.util.Log.i("TracksUiTest", all.joinToString(" | "))
            assertTrue(all.any { it.startsWith("Pista 1: Sonido del video") })
            assertTrue(all.any { it.startsWith("Pista 2: Sonido elegido") })
            click(s, "Reproducir todo"); Thread.sleep(1500)
            s.onActivity { assertTrue(texts(it).contains("Pausar")) }
            ins.uiAutomation.executeShellCommand("screencap -p /sdcard/Download/pistas.png").close(); Thread.sleep(1500)
            click(s, "Pausar"); Thread.sleep(300)
            // Marcar de oído la pista 2 (elegida) a los ~1,5 s
            click(s, "Marcar la entrada de oído"); Thread.sleep(1500)
            click(s, "Tocá ahora para que entre acá"); Thread.sleep(300)
            s.onActivity { a ->
                val t = texts(a)
                android.util.Log.i("TracksUiTest", t.filter { it.startsWith("Listo") || it.startsWith("Entra en") }.joinToString(" | "))
                assertTrue(t.any { Regex("Listo: la pista entra en 1(,[3-9])? segundo|Listo: la pista entra en 2 segundos").containsMatchIn(it) })
            }
            click(s, "Quitar esta pista"); Thread.sleep(500)
        }
    }
}
