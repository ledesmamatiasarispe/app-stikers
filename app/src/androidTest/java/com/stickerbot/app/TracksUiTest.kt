package com.stickerbot.app

import android.content.Intent
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Recorre el editor de pistas: imágenes, sonidos, de oído, orden y abrir un proceso del chat con varias cosas. */
@RunWith(AndroidJUnit4::class)
class TracksUiTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext
    private val work = File(ctx.cacheDir, "prueba-ui").apply { deleteRecursively(); mkdirs() }
    private fun asset(name: String) = File(work, name).also { f -> ins.context.assets.open(name).use { i -> f.outputStream().use { i.copyTo(it) } } }

    private fun texts(a: TracksActivity): List<String> {
        val out = ArrayList<String>()
        fun walk(v: View) {
            if (v.visibility != View.VISIBLE) return
            (v as? TextView)?.text?.toString()?.takeIf { it.isNotBlank() }?.let { out.add(it) }
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(a.window.decorView); return out
    }

    private fun shot(name: String) {
        ins.uiAutomation.executeShellCommand("screencap -p /sdcard/Download/$name.png").close(); Thread.sleep(1200)
    }

    private fun click(s: ActivityScenario<TracksActivity>, text: String) = s.onActivity { a ->
        val found = ArrayList<View>()
        a.window.decorView.findViewsWithText(found, text, View.FIND_VIEWS_WITH_TEXT)
        assertTrue("No encontré «$text» en: ${texts(a)}", found.isNotEmpty())
        var v: View? = found.first()
        while (v != null && !v.isClickable) v = v.parent as? View
        v!!.performClick()
    }

    private fun has(s: ActivityScenario<TracksActivity>, re: String) = s.onActivity { a ->
        val t = texts(a)
        assertTrue("No está «$re» en: $t", t.any { Regex(re).containsMatchIn(it) })
    }

    @Test fun recorrido() {
        val intent = TracksActivity.intentFrom(ctx, asset("video.mp4"), false, 1000, 4000,
            ownSound = false, sound = asset("audio.m4a"), soundStart = 0, repeat = false)
        ActivityScenario.launch<TracksActivity>(intent).use { s ->
            Thread.sleep(4000)
            has(s, "^Editor de pistas$"); has(s, "^Imagen 1: Video$"); has(s, "^Sonido 1: sonido elegido$"); has(s, "^Agregar un sonido$")
            shot("pistas-inicio")
            click(s, "Escuchar cómo queda"); Thread.sleep(800); has(s, "Parar"); click(s, "Parar")

            click(s, "Agregar un sonido"); Thread.sleep(500)
            has(s, "Grabar con el micrófono")
            click(s, "El sonido del video"); Thread.sleep(2500)
            has(s, "^Sonido del video$"); has(s, "Suena junto con la imagen")
            click(s, "Listo, volver"); Thread.sleep(500)

            click(s, "Sonido 1: sonido elegido"); Thread.sleep(500)
            has(s, "¿Cuándo empieza a sonar\\?"); has(s, "¿Cuánto suena\\?")
            click(s, "Elegir de oído cuándo empieza"); Thread.sleep(1500)
            click(s, "Tocá ahora para que empiece acá"); Thread.sleep(300)
            has(s, "Listo: empieza en 1,[3-9] segundos|Listo: empieza en 2 segundos")
            click(s, "Se repite hasta el final: no"); has(s, "Se repite hasta el final: sí")
            click(s, "Listo, volver"); Thread.sleep(500)
            has(s, "Empieza en 1,[3-9] segundos.*repitiéndose|Empieza en 2 segundos.*repitiéndose")

            click(s, "Imagen 1: Video"); Thread.sleep(500)
            has(s, "¿Desde dónde del video\\?"); has(s, "¿Cuánto dura\\?")
            s.onActivity { it.onBackPressedDispatcher.onBackPressed() }; Thread.sleep(500)
            has(s, "^Sonidos$")
        }
    }

    /** Un proceso del chat con video + sticker + video + audio se abre entero, y el orden se puede cambiar. */
    @Test fun procesoConVariasCosas() {
        val assets = ins.context.assets
        val io = object : Conversation.IO {
            override fun reply(text: String) {}
            override fun sendSticker(s: SoundSticker) {}
            override fun download(id: String, dest: File) { assets.open(id).use { i -> dest.outputStream().use { i.copyTo(it) } } }
            override fun downloadLink(url: String, dest: File) = error("sin red")
            override fun log(msg: String) {}
        }
        val dir = BotEngine.processDir(ctx).apply { deleteRecursively() }
        val c = Conversation(io, File(ctx.cacheDir, "bot-ui").apply { mkdirs() }, dir)
        fun say(kind: String, id: String) {
            val m = if (kind == "texto") Conversation.Incoming(kind, "x", id) else Conversation.Incoming(kind, id, "")
            if (c.wants(m)) c.handle(m)
        }
        say("video", "video.mp4"); say("sticker", "corto.webp"); say("texto", "2"); say("audio", "largo.m4a")   // largo: el bot pregunta qué parte, todavía no sale el sticker
        say("audio", "audio.m4a")   // se suma
        val intent = Intent(ctx, TracksActivity::class.java).putExtra(TracksActivity.EXTRA_PROCESO, true)
        ActivityScenario.launch<TracksActivity>(intent).use { s ->
            Thread.sleep(6000)
            has(s, "Tenés 2 imágenes y")
            has(s, "^Imagen 1: Video$"); has(s, "^Imagen 2: Sticker")
            has(s, "^Sonido 1: sonido elegido$"); has(s, "^Sonido 2: audio")
            has(s, "El sticker dura .* la suma de las imágenes")
            shot("pistas-proceso")
            click(s, "Imagen 2: Sticker"); Thread.sleep(500)
            click(s, "Pasar antes"); Thread.sleep(500)
            has(s, "^Imagen 1: Sticker"); has(s, "Se ve desde 0 segundos")
            click(s, "Listo, volver"); Thread.sleep(500)
            has(s, "^Imagen 2: Video$")
            click(s, "Escuchar cómo queda"); Thread.sleep(1500); click(s, "Parar")
        }
    }
}
