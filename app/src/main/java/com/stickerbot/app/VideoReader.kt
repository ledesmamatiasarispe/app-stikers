package com.stickerbot.app

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.util.Log
import java.io.File
import kotlin.math.max
import kotlin.math.min

/**
 * Lee cuadros de un video de corrido (una sola pasada con el decodificador), en vez de buscar cada cuadro
 * por separado: buscar uno obliga a decodificar desde el último cuadro clave, y en un sticker largo eso
 * se repite cientos de veces.
 */
object VideoReader {

    /**
     * Un cuadro cuadrado de [size] px para cada tiempo pedido (en ms, en cualquier orden y con repetidos).
     * Si algo falla con el decodificador, usa el método lento de antes.
     */
    fun frames(file: File, timesMs: List<Long>, size: Int, progress: (String) -> Unit = {}): List<Bitmap> {
        if (timesMs.isEmpty()) return emptyList()
        return try {
            sequential(file, timesMs, size, progress)
        } catch (e: Exception) {
            Log.w("VideoReader", "Decodificación de corrido falló, uso el método lento: ${e.message}")
            slow(file, timesMs, size, progress)
        }
    }

    internal fun sequential(file: File, timesMs: List<Long>, size: Int, progress: (String) -> Unit): List<Bitmap> {
        val wanted = timesMs.map { it * 1000 }.distinct().sorted()
        val got = HashMap<Long, Bitmap>()
        val rotation = MediaMetadataRetriever().use {
            it.setDataSource(file.path)
            it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        }
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            ex.setDataSource(file.path)
            val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
                ?: throw StickerException("No encontré imagen en ese video.")
            ex.selectTrack(track)
            val fmt = ex.getTrackFormat(track)
            val fps = if (fmt.containsKey(MediaFormat.KEY_FRAME_RATE)) fmt.getInteger(MediaFormat.KEY_FRAME_RATE).coerceIn(1, 240) else 30
            val half = 500_000L / fps // medio cuadro
            fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            val c = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!).also { codec = it }
            c.configure(fmt, null, null, 0)
            c.start()
            ex.seekTo(wanted.first(), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            val info = MediaCodec.BufferInfo()
            var next = 0 // próximo tiempo pedido sin cuadro
            var inputDone = false
            var last: Bitmap? = null
            while (next < wanted.size) {
                if (!inputDone) {
                    val i = c.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val n = ex.readSampleData(c.getInputBuffer(i)!!, 0)
                        if (n < 0) { c.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
                        else { c.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val o = c.dequeueOutputBuffer(info, 10_000)
                if (o < 0) continue
                val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                val pts = info.presentationTimeUs
                // Este cuadro sirve para los tiempos pedidos que ya llegaron (hasta medio cuadro después).
                if (info.size > 0 && next < wanted.size && wanted[next] <= pts + half) {
                    val bmp = c.getOutputImage(o)?.use { img -> toBitmap(img, rotation, size) }
                    if (bmp != null) {
                        while (next < wanted.size && wanted[next] <= pts + half) { got[wanted[next]] = bmp; next++ }
                        last = bmp
                        if (got.size % 10 == 0) progress("Leyendo el video, cuadro ${min(next, wanted.size)} de ${wanted.size}")
                    }
                }
                c.releaseOutputBuffer(o, false)
                if (eos) break
            }
            // Lo que quedó después del final del video: el último cuadro.
            val fallback = last ?: throw StickerException("No pude leer el video.")
            while (next < wanted.size) { got[wanted[next]] = fallback; next++ }
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            codec?.release()
            ex.release()
        }
        return timesMs.map { got[it * 1000]!! }
    }

    /** YUV del decodificador → Bitmap, achicado y girado, y después cuadrado. */
    private fun toBitmap(img: android.media.Image, rotation: Int, size: Int): Bitmap {
        if (img.format != ImageFormat.YUV_420_888) throw IllegalStateException("formato ${img.format}")
        val crop = img.cropRect
        val w = crop.width(); val h = crop.height()
        // Se convierte ya achicado (el lado corto queda en ~1,5 veces el sticker), para que sea rápido.
        val step = max(1, min(w, h) / (size * 3 / 2))
        val ow = w / step; val oh = h / step
        val px = IntArray(ow * oh)
        val (yP, uP, vP) = img.planes.let { Triple(it[0], it[1], it[2]) }
        val yb = yP.buffer; val ub = uP.buffer; val vb = vP.buffer
        val yRow = yP.rowStride; val yPix = yP.pixelStride
        val uRow = uP.rowStride; val uPix = uP.pixelStride
        val vRow = vP.rowStride; val vPix = vP.pixelStride
        for (oy in 0 until oh) {
            val y = crop.top + oy * step
            for (ox in 0 until ow) {
                val x = crop.left + ox * step
                val yy = (yb.get(y * yRow + x * yPix).toInt() and 0xff) - 16
                val u = (ub.get((y / 2) * uRow + (x / 2) * uPix).toInt() and 0xff) - 128
                val v = (vb.get((y / 2) * vRow + (x / 2) * vPix).toInt() and 0xff) - 128
                val c = 1192 * max(0, yy)
                val r = ((c + 1634 * v) shr 10).coerceIn(0, 255)
                val g = ((c - 833 * v - 400 * u) shr 10).coerceIn(0, 255)
                val b = ((c + 2066 * u) shr 10).coerceIn(0, 255)
                px[oy * ow + ox] = (0xff shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        var bmp = Bitmap.createBitmap(px, ow, oh, Bitmap.Config.ARGB_8888)
        if (rotation % 360 != 0) {
            val r = Bitmap.createBitmap(bmp, 0, 0, ow, oh, Matrix().apply { postRotate(rotation.toFloat()) }, true)
            bmp.recycle(); bmp = r
        }
        return StickerMaker.toSquare(bmp, size).also { bmp.recycle() }
    }

    /** El método de antes: un cuadro por vez con MediaMetadataRetriever. */
    internal fun slow(file: File, timesMs: List<Long>, size: Int, progress: (String) -> Unit): List<Bitmap> =
        MediaMetadataRetriever().use { r ->
            r.setDataSource(file.path)
            val cache = HashMap<Long, Bitmap>()
            timesMs.mapIndexed { i, t ->
                cache.getOrPut(t) {
                    if (i % 10 == 0) progress("Leyendo el video, cuadro ${i + 1} de ${timesMs.size}")
                    val us = t * 1000
                    val f = r.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST, size * 3 / 2, size * 3 / 2)
                        ?: r.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST)
                        ?: throw StickerException("No pude leer el video.")
                    StickerMaker.toSquare(f, size).also { f.recycle() }
                }
            }
        }
}
