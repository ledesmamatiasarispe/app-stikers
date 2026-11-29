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

    /** Una imagen vertical o apaisada llena todo el cuadrado (sin bordes vacíos). */
    @Test fun imagenLlenaElCuadrado() {
        for ((w, h) in listOf(90 to 160, 160 to 90)) {
            val src = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            src.eraseColor(android.graphics.Color.RED)
            val sq = StickerMaker.toSquare(src)
            assertEquals(512, sq.width); assertEquals(512, sq.height)
            for ((x, y) in listOf(2 to 2, 509 to 2, 2 to 509, 509 to 509, 256 to 256))
                assertEquals("punto $x,$y de ${w}x$h", 255, android.graphics.Color.alpha(sq.getPixel(x, y)))
            val fit = StickerMaker.toSquare(src, fit = true)
            assertEquals(0, android.graphics.Color.alpha(fit.getPixel(2, 2)))
        }
    }

    @Test fun videoConSuSonido() = check("video", StickerMaker.make(asset("video.mp4"), null, work), 6)
    /** Largos (hasta 1 minuto): tienen que entrar en 500 KB y la animación cubrir todo el sonido. */
    @Test fun fotoConAudioLargo() = check("foto 15 s", StickerMaker.make(asset("foto.png"), asset("largo.m4a"), work), 15)
    @Test fun videoConAudioLargoSeRepite() = check("video 15 s", StickerMaker.make(asset("video.mp4"), asset("largo.m4a"), work), 15)
    @Test fun videoDeUnMinuto() = check("video 60 s",
        StickerMaker.make(asset("video.mp4"), asset("largo.m4a"), work, lengthMs = 60_000, repeat = true), 60)
    @Test fun gifDeVeinteSegundos() = check("gif 20 s",
        StickerMaker.make(asset("anim.gif"), asset("largo.m4a"), work, lengthMs = 20_000, repeat = true), 20)
    @Test fun videoDesdeSegundo2Por3() = check("video 2+3", StickerMaker.make(asset("video.mp4"), null, work, 2000, 3000), 3)
    @Test fun videoConAudioAparte() = check("video+audio", StickerMaker.make(asset("video.mp4"), asset("audio.m4a"), work), 5)
    @Test fun stickerCortoConAudio() = check("sticker corto", StickerMaker.make(asset("corto.webp"), asset("audio.m4a"), work), 5)
    @Test fun stickerPesadoConAudio() = check("sticker pesado", StickerMaker.make(asset("pesado.webp"), asset("audio.m4a"), work), 5)
    @Test fun fotoConAudio() = check("foto", StickerMaker.make(asset("foto.png"), asset("audio.m4a"), work), 5)
    @Test fun audioLargoDesde7() = check("audio largo", StickerMaker.make(asset("video.mp4"), asset("largo.m4a"), work, 7000, 4000), 4)
    @Test fun gifConAudio() {
        assertEquals(StickerMaker.Kind.GIF, StickerMaker.kindOf(asset("anim.gif")))
        check("gif", StickerMaker.make(asset("anim.gif"), asset("audio.m4a"), work), 5)
    }
    @Test fun gifTransparenteEntrelazado() {
        val f = asset("trans.gif")
        val info = GifDecoder.info(f.readBytes())
        assertEquals(6, info.frameCount); assertEquals(480, info.totalMs); assertEquals(64, info.width)
        // Cuadro 2 (i=2): cuadrado rojo en x 16..31, y 10..25; fondo transparente; el cuadro anterior se borró.
        var seen = 0
        GifDecoder.decode(f.readBytes()) { bmp, i ->
            if (i == 2) {
                assertEquals(0xFFFF0000.toInt(), bmp.getPixel(20, 15))
                assertEquals(0, bmp.getPixel(10, 15) ushr 24) // donde estaba el cuadro 1: transparente
                assertEquals(0, bmp.getPixel(60, 40) ushr 24)
            }
            if (i == 3) assertEquals(0xFF0000FF.toInt(), bmp.getPixel(28, 20))
            seen++
        }
        assertEquals(6, seen)
        check("gif transparente", StickerMaker.make(f, asset("audio.m4a"), work, 0, 3000), 3)
    }
    @Test fun audioCortoRepetido() {
        val corto = File(work, "corto.ogg")
        Audio.encodeOgg(Audio.fit(Audio.decode(asset("audio.m4a"), 0, 1500), 1500, false), corto)
        assertTrue(Audio.durationMs(corto) in 1300..1700)
        check("repetido", StickerMaker.make(asset("corto.webp"), corto, work, lengthMs = 5000, repeat = true), 5)
    }
}
