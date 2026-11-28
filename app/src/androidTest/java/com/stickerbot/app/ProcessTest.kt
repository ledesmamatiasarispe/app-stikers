package com.stickerbot.app

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Simula una conversación con el bot y revisa el «proceso actual» que queda para el editor. */
@RunWith(AndroidJUnit4::class)
class ProcessTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val assets = InstrumentationRegistry.getInstrumentation().context.assets
    private val replies = ArrayList<String>()
    private var stickers = 0

    private val io = object : Conversation.IO {
        override fun reply(text: String) { replies += text; Log.i("ProcessTest", "BOT: $text") }
        override fun sendSticker(s: SoundSticker) { stickers++ }
        override fun download(id: String, dest: File) { assets.open(id).use { i -> dest.outputStream().use { i.copyTo(it) } } }
        override fun downloadLink(url: String, dest: File) = error("sin red")
        override fun log(msg: String) { Log.i("ProcessTest", msg) }
    }

    @Test fun procesoQuedaParaElEditor() {
        val dir = BotEngine.processDir(ctx).apply { deleteRecursively() }
        val c = Conversation(io, File(ctx.cacheDir, "bot-prueba").apply { mkdirs() }, dir)
        fun say(kind: String, idOrText: String) {
            val m = if (kind == "texto") Conversation.Incoming(kind, "x", idOrText) else Conversation.Incoming(kind, idOrText, "")
            if (c.wants(m)) c.handle(m)
        }
        say("video", "video.mp4")
        var p = ProcessStore.load(dir); assertNotNull(p); assertTrue(p!!.active); assertEquals("video", p.kind)
        say("texto", "2")
        say("audio", "largo.m4a")         // audio de 15 s → pregunta qué parte
        say("texto", "2"); say("texto", "7"); say("texto", "3")
        assertEquals(1, stickers)
        p = ProcessStore.load(dir)!!
        Log.i("ProcessTest", "Proceso: ${p.summary}")
        assertTrue(p.active)              // queda en «ajustar», el bot sigue esperando
        assertFalse(p.ownSound); assertNotNull(p.sound)
        assertEquals(7000, p.start); assertEquals(3000, p.length)
        assertTrue(p.visual.exists() && p.sound!!.exists())
        c.finishedInApp()
        assertFalse(ProcessStore.load(dir)!!.active)
        say("sticker", "corto.webp")
        p = ProcessStore.load(dir)!!
        assertEquals("sticker", p.kind); assertTrue(p.active)
        Log.i("ProcessTest", "Proceso sticker: ${p.summary}")
    }

    /** Deja un proceso de video + audio largo (desde 7 s, 3 s) para abrirlo en el editor. */
    @Test fun procesoVideoConAudio() {
        val dir = BotEngine.processDir(ctx).apply { deleteRecursively() }
        val c = Conversation(io, File(ctx.cacheDir, "bot-prueba2").apply { mkdirs() }, dir)
        fun say(kind: String, idOrText: String) {
            val m = if (kind == "texto") Conversation.Incoming(kind, "x", idOrText) else Conversation.Incoming(kind, idOrText, "")
            if (c.wants(m)) c.handle(m)
        }
        say("video", "video.mp4"); say("texto", "2"); say("audio", "largo.m4a")
        say("texto", "2"); say("texto", "7"); say("texto", "3")
        assertEquals(7000, ProcessStore.load(dir)!!.start)
    }
}
