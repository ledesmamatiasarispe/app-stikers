package com.stickerbot.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import java.io.File
import kotlin.math.max
import kotlin.math.min

/**
 * Una imagen de la secuencia del editor de pistas: video, GIF, sticker animado o foto.
 * Las imágenes van una detrás de otra; cada una dura [lengthMs] y, si es animada y más corta, se repite.
 */
class Clip(val file: File, val type: Type, val sourceMs: Long, val hasSound: Boolean) {
    enum class Type { VIDEO, GIF, ANIMATED_WEBP, STILL }

    /** Desde dónde del video empieza (solo videos). */
    var startMs = 0L
    var lengthMs = min(StickerMaker.MAX_MS, if (type == Type.VIDEO || type == Type.GIF || type == Type.ANIMATED_WEBP) max(500, sourceMs) else StickerMaker.MAX_MS)

    /** Cuánto dura la parte que se repite (si el video, desde startMs, es más corto que lengthMs). */
    val loopSpanMs: Long get() = when (type) {
        Type.VIDEO -> max(1, min(lengthMs, sourceMs - startMs))
        Type.STILL -> lengthMs
        else -> max(1, sourceMs)
    }

    val label: String get() = when (type) {
        Type.VIDEO -> "Video"
        Type.GIF -> "GIF animado"
        Type.ANIMATED_WEBP -> "Sticker animado"
        Type.STILL -> if (isWebp) "Sticker" else "Foto"
    }

    private val isWebp get() = file.inputStream().use { s -> ByteArray(12).also { s.read(it) } }.let { String(it, 8, 4, Charsets.US_ASCII) == "WEBP" }

    companion object {
        /** Mira el archivo y arma la imagen con su tipo y duración. */
        fun from(file: File): Clip {
            return when (StickerMaker.kindOf(file)) {
                StickerMaker.Kind.VIDEO -> {
                    val ms = StickerMaker.videoDurationMs(file)
                    if (ms <= 0) throw StickerException("No pude leer ese video.")
                    Clip(file, Type.VIDEO, ms, Audio.hasAudio(file))
                }
                StickerMaker.Kind.GIF -> Clip(file, Type.GIF, GifDecoder.info(file.readBytes()).totalMs.toLong(), false)
                StickerMaker.Kind.ANIMATED_WEBP -> Clip(file, Type.ANIMATED_WEBP, WebpTools.durationMs(file.readBytes()).toLong(), false)
                StickerMaker.Kind.IMAGE -> Clip(file, Type.STILL, 0, false)
            }
        }
    }
}

object VisualSequence {
    fun totalMs(clips: List<Clip>) = clips.sumOf { it.lengthMs }

    /** Dónde empieza cada imagen dentro del sticker. */
    fun starts(clips: List<Clip>): LongArray {
        val out = LongArray(clips.size); var t = 0L
        clips.forEachIndexed { i, c -> out[i] = t; t += c.lengthMs }
        return out
    }

    /**
     * Cuadros cuadrados de [size] px, uno cada [frameMs], para [durMs] en total.
     * Si las imágenes suman menos que durMs, la secuencia se repite.
     */
    fun frames(clips: List<Clip>, durMs: Long, frameMs: Int, size: Int, progress: (String) -> Unit = {}): List<Bitmap> {
        if (clips.isEmpty()) throw StickerException("Falta la imagen.")
        val total = max(1, totalMs(clips))
        val st = starts(clips)
        val count = max(2, (durMs / frameMs).toInt())
        // Para cada cuadro del sticker: qué imagen y en qué momento de ella.
        val clipOf = IntArray(count); val localOf = LongArray(count)
        for (i in 0 until count) {
            val t = (i.toLong() * frameMs) % total
            var c = st.indexOfLast { it <= t }.coerceAtLeast(0)
            while (c < clips.size - 1 && clips[c].lengthMs <= 0) c++
            clipOf[i] = c; localOf[i] = t - st[c]
        }
        val out = arrayOfNulls<Bitmap>(count)
        var done = 0
        clips.forEachIndexed { ci, clip ->
            val idx = (0 until count).filter { clipOf[it] == ci }
            if (idx.isEmpty()) return@forEachIndexed
            when (clip.type) {
                Clip.Type.VIDEO -> MediaMetadataRetriever().use { r ->
                    r.setDataSource(clip.file.path)
                    val span = clip.loopSpanMs
                    for (i in idx) {
                        if (done % 10 == 0) progress("Leyendo las imágenes, cuadro ${done + 1} de $count")
                        val us = (clip.startMs + localOf[i] % span).coerceAtMost(clip.sourceMs - 1) * 1000
                        val f = r.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST, size * 3 / 2, size * 3 / 2)
                            ?: r.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST)
                            ?: throw StickerException("No pude leer el video.")
                        out[i] = StickerMaker.toSquare(f, size).also { f.recycle() }
                        done++
                    }
                }
                Clip.Type.GIF -> {
                    val bytes = clip.file.readBytes()
                    val info = GifDecoder.info(bytes)
                    val gs = info.delaysMs.toList().runningFold(0) { a, d -> a + d }
                    val wanted = HashMap<Int, MutableList<Int>>()
                    for (i in idx) {
                        val t = (localOf[i] % max(1, info.totalMs)).toInt()
                        wanted.getOrPut(gs.indexOfLast { it <= t }.coerceIn(0, info.frameCount - 1)) { ArrayList() }.add(i)
                    }
                    progress("Leyendo el GIF")
                    GifDecoder.decode(bytes) { bmp, f -> wanted[f]?.let { l -> val sq = StickerMaker.toSquare(bmp, size); l.forEach { out[it] = sq } } }
                    done += idx.size
                }
                Clip.Type.ANIMATED_WEBP -> {
                    progress("Leyendo el sticker")
                    val fr = WebpTools.decodeFrames(clip.file.readBytes())
                    val ws = fr.map { it.second }.runningFold(0) { a, d -> a + d }
                    val tot = max(1, ws.last())
                    val cache = HashMap<Int, Bitmap>()
                    for (i in idx) {
                        val t = (localOf[i] % tot).toInt()
                        val k = ws.indexOfLast { it <= t }.coerceIn(0, fr.size - 1)
                        out[i] = cache.getOrPut(k) { StickerMaker.toSquare(fr[k].first, size) }
                    }
                    done += idx.size
                }
                Clip.Type.STILL -> {
                    val bmp = BitmapFactory.decodeFile(clip.file.path) ?: throw StickerException("No pude abrir esa imagen.")
                    val sq = StickerMaker.toSquare(bmp, size)
                    for (i in idx) out[i] = sq
                    done += idx.size
                }
            }
        }
        val first = out.firstOrNull { it != null } ?: throw StickerException("No pude leer las imágenes.")
        return out.map { it ?: first }
    }
}
