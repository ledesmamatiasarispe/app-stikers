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
    private const val MAX_BYTES = 960 * 1024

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
             progress: (String) -> Unit = {}): SoundSticker {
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
        return makeWithPcm(visual, pcm, work, vStart, vLen, progress)
    }

    /**
     * Arma el sticker con un sonido ya preparado (por ejemplo, la mezcla del editor de pistas).
     * La duración del sticker es la del sonido. visualStartMs / visualLengthMs: qué parte del video mostrar.
     */
    fun makeWithPcm(visual: File, pcm: Pcm, work: File, visualStartMs: Long = 0, visualLengthMs: Long = Long.MAX_VALUE,
                    progress: (String) -> Unit = {}): SoundSticker {
        val dur = pcm.durationMs.coerceIn(300, MAX_MS)
        if (Audio.isSilent(pcm)) throw StickerException("La mezcla es puro silencio. Revisá el volumen de las pistas.")

        progress("Preparando la imagen")
        val webpBytes = when (kindOf(visual)) {
            Kind.ANIMATED_WEBP -> animatedSticker(visual.readBytes(), dur, progress)
            Kind.GIF -> gifSticker(visual.readBytes(), dur, progress)
            Kind.IMAGE -> {
                val bmp = BitmapFactory.decodeFile(visual.path) ?: throw StickerException("No pude abrir esa imagen.")
                val sq = toSquare(bmp)
                // Imagen quieta: pocos cuadros largos (no hace falta más para que dure lo que el sonido).
                val count = max(2, ceil(dur / 5000.0).toInt())
                encode(List(count) { sq }, ceil(dur.toDouble() / count).toInt(), progress)
            }
            Kind.VIDEO -> {
                // La parte de video pedida; si es más corta que el sonido, se repite.
                encode(videoFrames(visual, visualStartMs, dur, loopLength = visualLengthMs, progress), frameMs(dur), progress)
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
    fun makeSequence(clips: List<Clip>, pcm: Pcm, work: File, progress: (String) -> Unit = {}): SoundSticker {
        val dur = pcm.durationMs.coerceIn(300, MAX_MS)
        if (Audio.isSilent(pcm)) throw StickerException("La mezcla es puro silencio. Revisá el volumen de los sonidos.")
        progress("Preparando la imagen")
        val per = frameMs(dur)
        val webpBytes = encode(VisualSequence.frames(clips, dur, per, SIZE, progress), per, progress)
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
        return MediaMetadataRetriever().use { r ->
            r.setDataSource(file.path)
            List(count) { i ->
                if (i % 10 == 0) progress("Leyendo el video, cuadro ${i + 1} de $count")
                val t = (startMs + (i.toLong() * step) % span).coerceAtMost(videoDur - 1)
                val us = t * 1000
                val f = r.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST, 768, 768)
                    ?: r.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST)
                    ?: throw StickerException("No pude leer el video.")
                toSquare(f).also { f.recycle() }
            }
        }
    }

    private fun animatedSticker(bytes: ByteArray, durMs: Long, progress: (String) -> Unit): ByteArray {
        // 1º: repetir los cuadros tal cual, sin perder calidad.
        WebpTools.loop(bytes, durMs)?.let { if (it.size <= MAX_BYTES) return it }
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
        return encode(out, perFrame, progress)
    }

    /** GIF animado: se toman los cuadros que tocan en cada instante, repitiendo la animación. */
    private fun gifSticker(bytes: ByteArray, durMs: Long, progress: (String) -> Unit): ByteArray {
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
        return encode(out.map { it ?: fallback }, perFrame, progress)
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

    /** Comprime probando calidades y salteando cuadros hasta que entre en el peso máximo. */
    private fun encode(frames: List<Bitmap>, frameMs: Int, progress: (String) -> Unit): ByteArray {
        val tries = listOf(1 to 75, 1 to 55, 1 to 40, 2 to 55, 2 to 35, 3 to 35, 3 to 20, 4 to 15)
        for ((n, t) in tries.withIndex()) {
            val (skip, q) = t
            if (n > 0) progress("Comprimiendo el sticker, intento ${n + 1}")
            val sel = frames.filterIndexed { i, _ -> i % skip == 0 }.let { if (it.size < 2) listOf(it[0], it[0]) else it }
            val b = AnimatedWebp.encode(sel, frameMs * skip, q)
            android.util.Log.i("StickerMaker", "intento ${n + 1}: ${sel.size} cuadros, calidad $q, ${b.size / 1024} KB")
            if (b.size <= MAX_BYTES) return b
        }
        throw StickerException("El sticker quedó demasiado pesado. Probá con menos segundos.")
    }
}
