package com.stickerbot.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.media.MediaMetadataRetriever
import java.io.File
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

class StickerException(msg: String) : Exception(msg)

/** Resultado listo para mandar por WhatsApp. */
class SoundSticker(val webp: File, val ogg: File, val seconds: Long, val waveform: ByteArray)

/**
 * Arma un sticker con sonido: WebP animado 512x512 (menos de ~1 MB) + audio Ogg/Opus.
 * La animación siempre se repite hasta cubrir el sonido (WhatsApp la corta al terminar).
 */
object StickerMaker {
    const val SIZE = 512
    /** Probado en WhatsApp: el sonido suena hasta unos 5 minutos; se deja 1 minuto (decisión del usuario). */
    const val MAX_MS = 60_000L
    /**
     * Peso máximo de la imagen. El límite oficial de los paquetes es 500 KB, pero en la prueba real (2026-11-29)
     * un sticker mandado al chat se movía con 973 KB y con 1,9 MB ya no (solo sonaba).
     */
    const val MAX_BYTES = 960 * 1024
    /** Más que esto casi no se nota y pesa mucho más. */
    private const val MAX_QUALITY = 92

    enum class Kind { ANIMATED_WEBP, GIF, IMAGE, VIDEO }

    fun kindOf(file: File): Kind {
        val head = file.inputStream().use { s -> ByteArray(16).also { s.read(it) } }
        val isWebp = String(head, 0, 4, Charsets.US_ASCII) == "RIFF" && String(head, 8, 4, Charsets.US_ASCII) == "WEBP"
        if (isWebp) return if (WebpTools.isAnimated(file.readBytes())) Kind.ANIMATED_WEBP else Kind.IMAGE
        if (GifDecoder.isGif(head)) return try {
            if (GifDecoder.info(file.readBytes()).frameCount > 1) Kind.GIF else Kind.IMAGE
        } catch (e: StickerException) { Kind.IMAGE }
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, opts)
        return if (opts.outWidth > 0) Kind.IMAGE else Kind.VIDEO
    }

    fun videoDurationMs(file: File): Long = MediaMetadataRetriever().use {
        it.setDataSource(file.path)
        it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
    }

    /**
     * visual: video, sticker o imagen. sound: archivo con el sonido, o null para usar el del propio video.
     * startMs / lengthMs: qué parte del sonido usar. repeat: repetir un sonido corto hasta completar lengthMs.
     */
    fun make(visual: File, sound: File?, work: File, startMs: Long = 0, lengthMs: Long = MAX_MS,
             repeat: Boolean = false, visualStartMs: Long? = null, visualLengthMs: Long? = null,
             text: StickerText? = null, progress: (String) -> Unit = {}): SoundSticker {
        val soundSrc = sound ?: visual
        if (!Audio.hasAudio(soundSrc)) throw StickerException(if (sound != null) "No encontré sonido en ese audio." else "Ese video no tiene sonido.")
        val total = Audio.durationMs(soundSrc).takeIf { it > 0 } ?: MAX_MS
        val start = startMs.coerceIn(0, max(0, total - 500))
        val dur = if (repeat) min(lengthMs, MAX_MS) else min(total - start, min(lengthMs, MAX_MS)).coerceAtLeast(300)

        progress("Preparando el sonido")
        val raw = Audio.decode(soundSrc, start, if (repeat) Long.MAX_VALUE / 4 else dur)
        if (Audio.isSilent(raw)) throw StickerException(
            if (start > 0) "Desde ahí el sonido es puro silencio." else "Ese sonido es puro silencio al principio.")
        val pcm = Audio.fit(raw, dur, repeat)
        val vStart = visualStartMs ?: if (sound == null) start else 0
        val vLen = visualLengthMs ?: if (sound == null) dur else Long.MAX_VALUE
        return makeWithPcm(visual, pcm, work, vStart, vLen, text, progress)
    }

    /**
     * Arma el sticker con un sonido ya preparado (por ejemplo, la mezcla del editor de pistas).
     * La duración del sticker es la del sonido. visualStartMs / visualLengthMs: qué parte del video mostrar.
     */
    fun makeWithPcm(visual: File, pcm: Pcm, work: File, visualStartMs: Long = 0, visualLengthMs: Long = Long.MAX_VALUE,
                    text: StickerText? = null, progress: (String) -> Unit = {}): SoundSticker {
        val tx = text?.takeUnless { it.isEmpty }
        val dur = pcm.durationMs.coerceIn(300, MAX_MS)
        if (Audio.isSilent(pcm)) throw StickerException("La mezcla es puro silencio. Revisá el volumen de las pistas.")

        progress("Preparando la imagen")
        val webpBytes = when (kindOf(visual)) {
            Kind.ANIMATED_WEBP -> animatedSticker(visual.readBytes(), dur, tx, progress)
            Kind.GIF -> gifSticker(visual.readBytes(), dur, tx, progress)
            Kind.IMAGE -> {
                val bmp = BitmapFactory.decodeFile(visual.path) ?: throw StickerException("No pude abrir esa imagen.")
                val sq = toSquare(bmp)
                // Imagen quieta: pocos cuadros largos (no hace falta más para que dure lo que el sonido).
                val count = max(2, ceil(dur / 5000.0).toInt())
                encode(List(count) { sq }, ceil(dur.toDouble() / count).toInt(), tx, progress)
            }
            Kind.VIDEO -> {
                // La parte de video pedida; si es más corta que el sonido, se repite.
                val t0 = System.currentTimeMillis()
                val fr = videoFrames(visual, visualStartMs, dur, loopLength = visualLengthMs, progress)
                val t1 = System.currentTimeMillis()
                encode(fr, frameMs(dur), tx, progress).also {
                    android.util.Log.i("StickerMaker", "leer video ${t1 - t0} ms, comprimir ${System.currentTimeMillis() - t1} ms")
                }
            }
        }
        val webp = File(work, "sticker-${System.nanoTime()}.webp").apply { writeBytes(webpBytes) }
        val ogg = File(work, "audio-${System.nanoTime()}.ogg")
        progress("Preparando el audio")
        Audio.encodeOgg(pcm, ogg)
        return SoundSticker(webp, ogg, max(1, Math.round(dur / 1000.0)), Audio.waveform(pcm))
    }

    /**
     * Cuánto dura cada cuadro: 10 por segundo hasta 12 s; en los más largos, unos 120 cuadros en total
     * (por el peso y por la memoria del teléfono). 1 minuto → 2 cuadros por segundo.
     */
    fun frameMs(durMs: Long): Int = max(100, (ceil(durMs / 120.0 / 10) * 10).toInt())

    /** Sticker de varias imágenes seguidas (editor de pistas) con un sonido ya mezclado. */
    fun makeSequence(clips: List<Clip>, pcm: Pcm, work: File, text: StickerText? = null,
                     progress: (String) -> Unit = {}): SoundSticker {
        val dur = pcm.durationMs.coerceIn(300, MAX_MS)
        if (Audio.isSilent(pcm)) throw StickerException("La mezcla es puro silencio. Revisá el volumen de los sonidos.")
        progress("Preparando la imagen")
        val per = frameMs(dur)
        val webpBytes = encode(VisualSequence.frames(clips, dur, per, SIZE, progress), per, text?.takeUnless { it.isEmpty }, progress)
        val webp = File(work, "sticker-${System.nanoTime()}.webp").apply { writeBytes(webpBytes) }
        val ogg = File(work, "audio-${System.nanoTime()}.ogg")
        progress("Preparando el audio")
        Audio.encodeOgg(pcm, ogg)
        return SoundSticker(webp, ogg, max(1, Math.round(dur / 1000.0)), Audio.waveform(pcm))
    }

    private fun videoFrames(file: File, startMs: Long, durMs: Long, loopLength: Long, progress: (String) -> Unit): List<Bitmap> {
        val videoDur = videoDurationMs(file).coerceAtLeast(1)
        val span = min(loopLength, videoDur - startMs).coerceAtLeast(1)
        val step = frameMs(durMs)
        val count = max(1, (durMs / step).toInt())
        val times = List(count) { i -> (startMs + (i.toLong() * step) % span).coerceAtMost(videoDur - 1) }
        return VideoReader.frames(file, times, SIZE, progress)
    }

    private fun animatedSticker(bytes: ByteArray, durMs: Long, text: StickerText?, progress: (String) -> Unit): ByteArray {
        // 1º: repetir los cuadros tal cual, sin perder calidad (con texto no se puede: hay que dibujarlo en cada cuadro).
        if (text == null) WebpTools.loop(bytes, durMs)?.let { if (it.size <= MAX_BYTES) return it }
        // 2º: si pesa mucho, se decodifican los cuadros y se vuelve a comprimir.
        progress("Achicando el sticker")
        val frames = WebpTools.decodeFrames(bytes)
        val perFrame = frameMs(durMs)
        val total = frames.sumOf { it.second }.coerceAtLeast(1)
        val count = max(1, (durMs / perFrame).toInt())
        // Cuadro que corresponde a cada instante, repitiendo la animación.
        val starts = frames.runningFold(0) { acc, f -> acc + f.second }
        val out = List(count) { i ->
            val t = ((i.toLong() * perFrame) % total).toInt()
            val idx = (starts.indexOfLast { it <= t }).coerceIn(0, frames.size - 1)
            toSquare(frames[idx].first)
        }
        return encode(out, perFrame, text, progress)
    }

    /** GIF animado: se toman los cuadros que tocan en cada instante, repitiendo la animación. */
    private fun gifSticker(bytes: ByteArray, durMs: Long, text: StickerText?, progress: (String) -> Unit): ByteArray {
        val info = GifDecoder.info(bytes)
        val starts = info.delaysMs.toList().runningFold(0) { acc, d -> acc + d }
        val total = info.totalMs.coerceAtLeast(1)
        val perFrame = frameMs(durMs)
        val count = max(2, (durMs / perFrame).toInt())
        // Qué cuadro del GIF va en cada cuadro del sticker.
        val wanted = HashMap<Int, MutableList<Int>>()
        for (i in 0 until count) {
            val t = ((i.toLong() * perFrame) % total).toInt()
            val idx = starts.indexOfLast { it <= t }.coerceIn(0, info.frameCount - 1)
            wanted.getOrPut(idx) { ArrayList() }.add(i)
        }
        progress("Leyendo el GIF")
        val out = arrayOfNulls<Bitmap>(count)
        GifDecoder.decode(bytes) { bmp, idx ->
            wanted[idx]?.let { list -> val sq = toSquare(bmp); list.forEach { out[it] = sq } }
        }
        val fallback = out.firstOrNull { it != null } ?: throw StickerException("No pude leer ese GIF.")
        return encode(out.map { it ?: fallback }, perFrame, text, progress)
    }

    /**
     * Lleva la imagen a un cuadrado de size x size. Llena todo el cuadrado (recorta lo que sobra a los costados
     * o arriba y abajo, centrado) para que el sticker se vea grande; con fit = true entra entera con bordes transparentes.
     */
    fun toSquare(src: Bitmap, size: Int = SIZE, fit: Boolean = false): Bitmap {
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val w = src.width.toFloat(); val h = src.height.toFloat()
        val scale = if (fit) min(size / w, size / h) else max(size / w, size / h)
        val dw = w * scale; val dh = h * scale
        val left = (size - dw) / 2; val top = (size - dh) / 2
        Canvas(out).drawBitmap(src, null, RectF(left, top, left + dw, top + dh), Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        return out
    }

    /**
     * Lo más nítido que entre en el peso máximo: primero sube la calidad hasta llenar el peso con todos los cuadros;
     * si ni así entra con buena calidad, saca cuadros de a poco (cada nivel deja bajar un poco más la calidad).
     */
    private fun encode(input: List<Bitmap>, frameMs: Int, text: StickerText?, progress: (String) -> Unit): ByteArray {
        val frames = text?.let { progress("Poniendo el texto"); it.applyTo(input) } ?: input
        val w = frames[0].width; val h = frames[0].height
        // (cada cuántos cuadros se toma uno, calidad mínima aceptable en ese nivel)
        val levels = listOf(1 to 60, 2 to 50, 3 to 42, 4 to 35, 6 to 25, 8 to 10)
        val qualities = (MAX_QUALITY downTo 10 step 5).toList()
        for ((li, level) in levels.withIndex()) {
            val (skip, floor) = level
            val last = li == levels.lastIndex
            val sel = frames.filterIndexed { i, _ -> i % skip == 0 }.let { if (it.size < 2) listOf(it[0], it[0]) else it }
            if (li > 0) progress("Ajustando el sticker para que entre en el peso, paso ${li + 1}")
            val plan = AnimatedWebp.plan(sel, frameMs * skip)
            try {
                // Calidad más alta que, según una muestra, entra en el peso (con un margen chico).
                val allowed = qualities.filter { last || it >= floor }
                var qi = allowed.indexOfFirst { AnimatedWebp.estimate(plan, it) <= MAX_BYTES * 97 / 100 }
                if (qi < 0) continue
                while (qi < allowed.size) {
                    val q = allowed[qi]
                    val b = AnimatedWebp.build(plan, w, h, q)
                    android.util.Log.i("StickerMaker", "${sel.size} cuadros (${plan.size} distintos), calidad $q, ${b.size / 1024} KB")
                    if (b.size <= MAX_BYTES) return b
                    qi++ // la muestra se quedó corta: un escalón menos
                }
            } finally { AnimatedWebp.release(plan) }
        }
        throw StickerException("El sticker quedó demasiado pesado. Probá con menos segundos.")
    }
}
