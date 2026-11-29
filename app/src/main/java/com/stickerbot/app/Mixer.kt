package com.stickerbot.app

import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Una pista de sonido del editor de pistas.
 *
 * - [cutStartMs]: desde qué momento del archivo se toma el sonido.
 * - [atMs]: en qué momento del sticker entra.
 * - [lengthMs]: cuánto del archivo suena.
 * - [loop]: repetir ese pedazo hasta el final del sticker.
 * - [volume]: en por ciento (100 = como está; 0 = muda; hasta 200).
 * - [followsVideo]: es el sonido del propio video; va pegado a la imagen (no se mueve aparte).
 */
class Track(
    var name: String,
    val file: File,
    val sourceMs: Long,
    val followsVideo: Boolean = false,
) {
    var cutStartMs = 0L
    var atMs = 0L
    var lengthMs = min(sourceMs, StickerMaker.MAX_MS)
    var loop = false
    var volume = 100

    /** Si es el sonido de un video de la secuencia: ese video (suena solo mientras se ve). */
    var clip: Clip? = null

    /** Sonido completo del archivo, decodificado una sola vez. */
    var pcm: Pcm? = null

    /** Lo máximo que puede sonar desde cutStart. */
    val availableMs get() = max(0, sourceMs - cutStartMs)

    /** Hasta qué momento del sticker suena (sin pasar de [stickerMs]). */
    fun endMs(stickerMs: Long): Long = if (loop) stickerMs else min(stickerMs, atMs + min(lengthMs, availableMs))
}

object Mixer {
    /** Más de esto no se decodifica (una canción entera de 10 minutos ocupa ~57 MB). */
    const val MAX_SOURCE_MS = 10 * 60 * 1000L

    /** Lugar de un sonido pegado a una imagen: entra en [atMs], dura [lengthMs], toma desde [sourceStartMs] y repite cada [loopSpanMs]. */
    class Slot(val atMs: Long, val lengthMs: Long, val sourceStartMs: Long, val loopSpanMs: Long)

    /**
     * Mezcla las pistas en un sonido de [stickerMs]. Para la pista del video, el corte sigue a la imagen:
     * empieza en [videoStartMs] (y si el video es más corto que el sticker, se repite como la imagen).
     * [solo]: si no es null, solo suena esa pista.
     */
    fun mix(tracks: List<Track>, stickerMs: Long, videoStartMs: Long, videoMs: Long, solo: Track? = null): Pcm =
        mix(tracks, stickerMs, solo) { Slot(0, stickerMs, videoStartMs, max(1, min(stickerMs, videoMs - videoStartMs))) }

    /** Igual, pero cada sonido pegado a una imagen dice su lugar con [slotOf]. */
    fun mix(tracks: List<Track>, stickerMs: Long, solo: Track? = null, slotOf: (Track) -> Slot?): Pcm {
        val n = (stickerMs * Pcm.RATE / 1000).toInt()
        val acc = IntArray(n)
        for (t in tracks) {
            if (solo != null && t !== solo) continue
            val src = t.pcm?.samples ?: continue
            if (src.isEmpty() || t.volume == 0) continue
            val gain = t.volume / 100.0
            if (t.followsVideo) {
                // Pegado a la imagen: suena mientras se ve, con el mismo corte y la misma repetición que el video.
                val slot = slotOf(t) ?: continue
                val from = (slot.sourceStartMs * Pcm.RATE / 1000).toInt()
                val span = (slot.loopSpanMs * Pcm.RATE / 1000).toInt().coerceAtLeast(1)
                val at = (slot.atMs * Pcm.RATE / 1000).toInt().coerceIn(0, n)
                val end = min(n.toLong(), (slot.atMs + slot.lengthMs) * Pcm.RATE / 1000).toInt()
                for (i in at until end) {
                    val j = from + (i - at) % span
                    if (j < src.size) acc[i] += (src[j] * gain).roundToInt()
                }
                continue
            }
            val from = (t.cutStartMs * Pcm.RATE / 1000).toInt()
            if (from >= src.size) continue
            val pieceLen = (min(t.lengthMs, t.availableMs) * Pcm.RATE / 1000).toInt()
                .coerceAtMost(src.size - from).coerceAtLeast(1)
            val at = (t.atMs * Pcm.RATE / 1000).toInt()
            val end = if (t.loop) n else min(n, at + pieceLen)
            for (i in at until end) {
                val k = i - at
                val j = from + if (t.loop) k % pieceLen else k
                if (j < src.size) acc[i] += (src[j] * gain).roundToInt()
            }
        }
        // Si la suma se pasa del máximo, se baja todo parejo (no se recorta, que suena feo).
        val peak = acc.maxOfOrNull { kotlin.math.abs(it) } ?: 0
        val scale = if (peak > Short.MAX_VALUE) Short.MAX_VALUE.toDouble() / peak else 1.0
        return Pcm(ShortArray(n) { (acc[it] * scale).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort() })
    }

    /** Escribe un WAV (16 bits, mono, 48 kHz), por si hace falta escucharlo con otro reproductor. */
    fun writeWav(p: Pcm, out: File) {
        val data = p.samples.size * 2
        val b = java.nio.ByteBuffer.allocate(44 + data).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + data).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(Pcm.RATE).putInt(Pcm.RATE * 2).putShort(2).putShort(16)
        b.put("data".toByteArray()).putInt(data)
        p.samples.forEach { b.putShort(it) }
        out.writeBytes(b.array())
    }
}
