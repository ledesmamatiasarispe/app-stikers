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
        assertTrue("$name pesa demasiado", b.size <= StickerMaker.MAX_BYTES)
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

    /** Guardar solo lo que cambia: al leerlo de vuelta, cada cuadro se ve igual que el original (más o menos). */
    @Test fun cuadrosParcialesSeLeenBien() {
        val base = android.graphics.Bitmap.createBitmap(512, 512, android.graphics.Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.BLUE) }
        val frames = (0 until 12).map { i ->
            base.copy(android.graphics.Bitmap.Config.ARGB_8888, true).also { b ->
                android.graphics.Canvas(b).drawRect(40f * i, 200f, 40f * i + 60, 260f, android.graphics.Paint().apply { color = android.graphics.Color.YELLOW })
            }
        } + List(5) { base }  // cuadros iguales: se juntan
        val full = AnimatedWebp.encode(frames, 100, 75, delta = false)
        val part = AnimatedWebp.encode(frames, 100, 75)
        Log.i("MediaTest", "parciales: entero ${full.size / 1024} KB, solo cambios ${part.size / 1024} KB")
        assertTrue("no achicó: entero ${full.size} B, solo cambios ${part.size} B", part.size * 5 < full.size * 2)
        assertEquals(1700, WebpTools.durationMs(part))
        val back = WebpTools.decodeFrames(part)
        // el cuadrado amarillo está donde tiene que estar en el cuadro 5, y no quedó rastro del cuadro 4
        val f5 = back.runningFold(0) { a, f -> a + f.second }.let { st -> back[st.indexOfLast { it <= 500 }].first }
        val y = f5.getPixel(40 * 5 + 30, 230); val old = f5.getPixel(40 * 4 + 10, 230)
        assertTrue("falta el amarillo", android.graphics.Color.red(y) > 200 && android.graphics.Color.blue(y) < 80)
        assertTrue("quedó un rastro", android.graphics.Color.blue(old) > 200 && android.graphics.Color.red(old) < 80)
        assertEquals(255, android.graphics.Color.alpha(f5.getPixel(5, 5)))
        // Sin líneas en los bordes de los bloques donde el color es parejo (el compresor de Android pinta de verde
        // lo transparente y antes eso manchaba el borde de cada bloque). Se salta la franja por donde pasó el amarillo:
        // en un borde nítido de verdad la compresión siempre mezcla un poco.
        var worst = 0; var wx = 0; var wy = 0
        for (yy in 0 until 512) for (xx in 0 until 512) {
            if (yy in 197 until 263) continue
            val c = f5.getPixel(xx, yy)
            val d = 255 - android.graphics.Color.blue(c) + android.graphics.Color.red(c) + android.graphics.Color.green(c)
            if (d > worst) { worst = d; wx = xx; wy = yy }
        }
        assertTrue("borde manchado en $wx,$wy (desvío $worst)", worst < 60)
    }

    /** Video de 16 s con mucho movimiento (como el de TikTok que se veía comprimido): tiene que entrar con buena calidad. */
    @Test fun videoMovidoDe16() = check("movido 16 s", StickerMaker.make(asset("movil.mp4"), null, work), 16)

    /** Leer de corrido da los mismos cuadros que buscarlos uno por uno (y bastante más rápido). */
    @Test fun lecturaDeCorridoIgualALaLenta() {
        for (name in listOf("video.mp4", "movil.mp4")) {
            val f = asset(name)
            val times = listOf(0L, 1000, 2500, 2500, 4100, 5900)
            val t0 = System.currentTimeMillis()
            val a = VideoReader.sequential(f, times, 512) {}
            val t1 = System.currentTimeMillis()
            val b = VideoReader.slow(f, times, 512) {}
            Log.i("MediaTest", "$name: de corrido ${t1 - t0} ms, lento ${System.currentTimeMillis() - t1} ms")
            for (k in times.indices) {
                var diff = 0L
                for (y in 0 until 512 step 16) for (x in 0 until 512 step 16) {
                    val p = a[k].getPixel(x, y); val q = b[k].getPixel(x, y)
                    diff += Math.abs(android.graphics.Color.red(p) - android.graphics.Color.red(q)) +
                        Math.abs(android.graphics.Color.green(p) - android.graphics.Color.green(q)) +
                        Math.abs(android.graphics.Color.blue(p) - android.graphics.Color.blue(q))
                }
                val mean = diff / (32 * 32 * 3)
                Log.i("MediaTest", "$name cuadro ${times[k]} ms: diferencia media $mean")
                assertTrue("$name cuadro ${times[k]}: diferencia $mean", mean < 25)
            }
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
    /** Texto propio: se dibuja donde se pidió, con borde, y un texto larguísimo se achica para entrar. */
    @Test fun textoPropio() {
        val abajo = StickerText("HOLA", StickerText.Position.ABAJO, StickerText.Size.GRANDE).layer()
        fun opaque(b: android.graphics.Bitmap, y0: Int, y1: Int) =
            (y0 until y1 step 4).sumOf { y -> (0 until 512 step 4).count { x -> android.graphics.Color.alpha(b.getPixel(x, y)) > 128 } }
        assertTrue("no hay texto abajo", opaque(abajo, 380, 512) > 50)
        assertEquals("hay texto arriba", 0, opaque(abajo, 0, 300))
        val arriba = StickerText("HOLA", StickerText.Position.ARRIBA).layer()
        assertTrue(opaque(arriba, 0, 130) > 30); assertEquals(0, opaque(arriba, 200, 512))
        // Borde negro y relleno blanco.
        var white = 0; var black = 0
        for (y in 380 until 512) for (x in 0 until 512) {
            val c = abajo.getPixel(x, y)
            if (android.graphics.Color.alpha(c) < 250) continue
            if (android.graphics.Color.red(c) > 240) white++ else if (android.graphics.Color.red(c) < 15) black++
        }
        assertTrue("blanco $white negro $black", white > 100 && black > 100)
        // Larguísimo: entra entero en la mitad de abajo.
        val largo = StickerText("Este es un texto larguísimo ".repeat(6), StickerText.Position.ABAJO, StickerText.Size.GRANDE).layer()
        assertEquals("se salió hacia arriba", 0, opaque(largo, 0, 290))
        // Sticker de verdad con texto, desde un sticker animado (con texto no sirve el atajo de repetir cuadros).
        check("con texto", StickerMaker.make(asset("corto.webp"), asset("audio.m4a"), work,
            text = StickerText("Buen día", StickerText.Position.ARRIBA)), 5)
        check("video con texto", StickerMaker.make(asset("video.mp4"), null, work, 0, 3000,
            text = StickerText("JAJA", StickerText.Position.MEDIO, color = StickerText.Color.AMARILLO)), 3)
    }

    /** Datos de la ventana del sticker (descripción y autor): se guardan en el archivo y el sticker sigue igual. */
    @Test fun datosDeLaVentana() {
        val st = StickerMaker.make(asset("corto.webp"), asset("audio.m4a"), work)
        val before = st.webp.readBytes()
        val after = WebpTools.withInfo(before, "Gato bailando, ñandú y 😂", "Matías")!!
        val info = WebpTools.info(after)!!
        assertEquals("Gato bailando, ñandú y 😂", info.getString("sticker-pack-name"))
        assertEquals("Matías", info.getString("sticker-pack-publisher"))
        assertTrue(WebpTools.isAnimated(after))
        assertEquals(WebpTools.durationMs(before), WebpTools.durationMs(after))
        assertEquals(WebpTools.decodeFrames(before).size, WebpTools.decodeFrames(after).size)
        // Bandera EXIF en VP8X, y el tamaño RIFF coincide con el archivo.
        assertEquals(0x08, after[20].toInt() and 0x08)
        val riff = (after[4].toInt() and 0xff) or ((after[5].toInt() and 0xff) shl 8) or ((after[6].toInt() and 0xff) shl 16) or ((after[7].toInt() and 0xff) shl 24)
        assertEquals(after.size - 8, riff)
        // Ponerlo dos veces reemplaza, no duplica.
        val twice = WebpTools.withInfo(after, "Otro", "")!!
        assertEquals("Otro", WebpTools.info(twice)!!.getString("sticker-pack-name"))
        assertTrue(twice.size < after.size)
        // Android lo sigue abriendo.
        assertTrue(android.graphics.BitmapFactory.decodeByteArray(twice, 0, twice.size) != null ||
            android.graphics.ImageDecoder.decodeDrawable(android.graphics.ImageDecoder.createSource(java.nio.ByteBuffer.wrap(twice))) != null)
    }

    @Test fun audioCortoRepetido() {
        val corto = File(work, "corto.ogg")
        Audio.encodeOgg(Audio.fit(Audio.decode(asset("audio.m4a"), 0, 1500), 1500, false), corto)
        assertTrue(Audio.durationMs(corto) in 1300..1700)
        check("repetido", StickerMaker.make(asset("corto.webp"), corto, work, lengthMs = 5000, repeat = true), 5)
    }
}
