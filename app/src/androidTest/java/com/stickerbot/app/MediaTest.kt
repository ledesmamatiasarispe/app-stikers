package com.stickerbot.app

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class MediaTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val work = File(ctx.cacheDir, "prueba").apply { deleteRecursively(); mkdirs() }

    private fun asset(name: String): File {
        val f = File(work, name)
        InstrumentationRegistry.getInstrumentation().context.assets.open(name).use { i -> f.outputStream().use { i.copyTo(it) } }
        return f
    }

    private fun check(name: String, s: SoundSticker, wantSec: Long) {
        val b = s.webp.readBytes()
        Log.i("MediaTest", "$name: ${b.size / 1024} KB, anim ${WebpTools.durationMs(b)} ms, ogg ${s.ogg.length()} B, ${s.seconds} s, ogg dur ${Audio.durationMs(s.ogg)} ms")
        assertTrue("$name pesa demasiado", b.size <= 500 * 1024)
        assertTrue("$name no es animado", WebpTools.isAnimated(b))
        assertTrue("$name animación corta", WebpTools.durationMs(b) >= s.seconds * 1000 - 600)
        assertTrue("$name ogg vacío", s.ogg.length() > 500)
        assertEquals("$name segundos", wantSec, s.seconds)
        assertEquals(64, s.waveform.size)
        val ogg = s.ogg.inputStream().use { i -> ByteArray(4).also { i.read(it) } }
        assertEquals("OggS", String(ogg))
    }

    @Test fun videoConSuSonido() = check("video", StickerMaker.make(asset("video.mp4"), null, work), 5)
    @Test fun videoDesdeSegundo2Por3() = check("video 2+3", StickerMaker.make(asset("video.mp4"), null, work, 2000, 3000), 3)
    @Test fun videoConAudioAparte() = check("video+audio", StickerMaker.make(asset("video.mp4"), asset("audio.m4a"), work), 5)
    @Test fun stickerCortoConAudio() = check("sticker corto", StickerMaker.make(asset("corto.webp"), asset("audio.m4a"), work), 5)
    @Test fun stickerPesadoConAudio() = check("sticker pesado", StickerMaker.make(asset("pesado.webp"), asset("audio.m4a"), work), 5)
    @Test fun fotoConAudio() = check("foto", StickerMaker.make(asset("foto.png"), asset("audio.m4a"), work), 5)
    @Test fun audioLargoDesde7() = check("audio largo", StickerMaker.make(asset("video.mp4"), asset("largo.m4a"), work, 7000, 4000), 4)
    @Test fun audioCortoRepetido() {
        val corto = File(work, "corto.ogg")
        Audio.encodeOgg(Audio.fit(Audio.decode(asset("audio.m4a"), 0, 1500), 1500, false), corto)
        assertTrue(Audio.durationMs(corto) in 1300..1700)
        check("repetido", StickerMaker.make(asset("corto.webp"), corto, work, repeat = true), 5)
    }
}
