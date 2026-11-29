package com.stickerbot.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class MixerTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val work = File(ctx.cacheDir, "prueba-mezcla").apply { deleteRecursively(); mkdirs() }
    private val dummy = File(work, "x")

    /** Pista sintética: un valor constante durante [ms]. */
    private fun const(v: Short, ms: Long) = Track("t", dummy, ms).apply { pcm = Pcm(ShortArray((ms * 48).toInt()) { v }) }
    private fun at(p: Pcm, ms: Long) = p.samples[(ms * 48).toInt()].toInt()

    @Test fun entraEnSuMomentoYDuraLoPedido() {
        val t = const(1000, 3000).apply { atMs = 1000; lengthMs = 1500 }
        val p = Mixer.mix(listOf(t), 4000, 0, 1)
        assertEquals(4000, p.durationMs)
        assertEquals(0, at(p, 500)); assertEquals(1000, at(p, 1200)); assertEquals(1000, at(p, 2400)); assertEquals(0, at(p, 2600))
    }

    @Test fun volumenYSuma() {
        val a = const(1000, 2000).apply { volume = 50 }
        val b = const(2000, 2000)
        assertEquals(2500, at(Mixer.mix(listOf(a, b), 2000, 0, 1), 1000))
        assertEquals(500, at(Mixer.mix(listOf(a, b), 2000, 0, 1, solo = a), 1000))
    }

    @Test fun repetirHastaElFinal() {
        val src = Pcm(ShortArray(48 * 1000) { if (it < 48 * 500) 1000 else 3000 })
        val t = Track("t", dummy, 1000).apply { pcm = src; loop = true; lengthMs = 1000; atMs = 500 }
        val p = Mixer.mix(listOf(t), 3000, 0, 1)
        assertEquals(0, at(p, 200)); assertEquals(1000, at(p, 700)); assertEquals(3000, at(p, 1200)); assertEquals(1000, at(p, 1700)); assertEquals(3000, at(p, 2200))
    }

    @Test fun corteDesdeYSinSaturar() {
        val src = Pcm(ShortArray(48 * 2000) { if (it < 48 * 1000) 100 else 30000 })
        val t1 = Track("t", dummy, 2000).apply { pcm = src; cutStartMs = 1000 }
        val t2 = Track("t", dummy, 2000).apply { pcm = src; cutStartMs = 1000 }
        val p = Mixer.mix(listOf(t1, t2), 1000, 0, 1)
        assertTrue(at(p, 500) in 32000..32767) // 60000 se baja parejo, no se recorta
    }

    @Test fun pegadoAlVideoSigueElCorte() {
        val src = Pcm(ShortArray(48 * 4000) { (it / 48 / 1000 * 1000 + 1000).toShort() }) // 1000,2000,3000,4000 por segundo
        val t = Track("v", dummy, 4000, followsVideo = true).apply { pcm = src; atMs = 999 }
        val p = Mixer.mix(listOf(t), 3000, videoStartMs = 2000, videoMs = 4000)
        assertEquals(3000, at(p, 100)); assertEquals(4000, at(p, 1500)); assertEquals(3000, at(p, 2100)) // se repite como la imagen
    }

    @Test fun stickerDeVariasPistasConArchivosReales() {
        fun asset(name: String) = File(work, name).also { f ->
            InstrumentationRegistry.getInstrumentation().context.assets.open(name).use { i -> f.outputStream().use { i.copyTo(it) } } }
        val video = asset("video.mp4")
        val propio = Track("v", video, Audio.durationMs(video), followsVideo = true).apply { pcm = Audio.decode(video); volume = 60 }
        val audio = asset("audio.m4a")
        val extra = Track("a", audio, Audio.durationMs(audio)).apply { pcm = Audio.decode(audio); atMs = 1500; lengthMs = 2000 }
        val mix = Mixer.mix(listOf(propio, extra), 4500, 1000, StickerMaker.videoDurationMs(video))
        val s = StickerMaker.makeWithPcm(video, mix, work, 1000)
        assertEquals(5, s.seconds) // 4,5 s se redondea a 5
        assertTrue(s.webp.length() in 1..StickerMaker.MAX_BYTES)
        assertTrue(Audio.durationMs(s.ogg) in 4200..4800)
    }

    @Test fun secuenciaDeImagenesConSuSonido() {
        fun asset(name: String) = File(work, name).also { f ->
            InstrumentationRegistry.getInstrumentation().context.assets.open(name).use { i -> f.outputStream().use { i.copyTo(it) } } }
        val video = Clip.from(asset("video.mp4")).apply { startMs = 1000; lengthMs = 2000 }
        val gif = Clip.from(asset("anim.gif")).apply { lengthMs = 1500 }
        val foto = Clip.from(asset("foto.png")).apply { lengthMs = 1000 }
        assertEquals(Clip.Type.VIDEO, video.type); assertEquals(Clip.Type.GIF, gif.type); assertEquals(Clip.Type.STILL, foto.type)
        val clips = listOf(gif, video, foto) // el video en el medio: su sonido suena de 1,5 a 3,5 s
        val starts = VisualSequence.starts(clips)
        assertEquals(1500, starts[1])
        val t = Track("v", video.file, Audio.durationMs(video.file), followsVideo = true).apply { clip = video; pcm = Audio.decode(video.file) }
        val mix = Mixer.mix(listOf(t), 4500) { tr -> tr.clip?.let { c -> val i = clips.indexOf(c); Mixer.Slot(starts[i], c.lengthMs, c.startMs, c.loopSpanMs) } }
        fun loud(fromMs: Long, toMs: Long) = (fromMs * 48 until toMs * 48).count { kotlin.math.abs(mix.samples[it.toInt()].toInt()) > 300 }
        assertEquals(0, loud(0, 1500)); assertEquals(0, loud(3500, 4500)); assertTrue(loud(1500, 3500) > 1000)
        val frames = VisualSequence.frames(clips, 4500, 100, 64)
        assertEquals(45, frames.size)
        assertTrue(frames[0] !== frames[20] && frames[20] !== frames[40])
        assertTrue(frames[36] === frames[44]) // la foto es el mismo cuadro
        val s = StickerMaker.makeSequence(clips, mix, work)
        assertTrue(s.webp.length() in 1..StickerMaker.MAX_BYTES)
        assertTrue(Audio.durationMs(s.ogg) in 4200..4800)
    }
}
