package com.stickerbot.app

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream

/**
 * Arma un WebP animado (el formato de los stickers animados de WhatsApp)
 * a partir de cuadros sueltos. Android sabe comprimir un cuadro a WebP pero no
 * sabe armar animaciones, así que el contenedor lo armamos a mano.
 */
object AnimatedWebp {

    fun encode(frames: List<Bitmap>, frameMs: Int, quality: Int): ByteArray {
        val w = frames[0].width
        val h = frames[0].height
        val body = ByteArrayOutputStream()

        val vp8x = ByteArray(10)
        vp8x[0] = (0x10 or 0x02).toByte() // tiene transparencia + es animación
        put24(vp8x, 4, w - 1)
        put24(vp8x, 7, h - 1)
        writeChunk(body, "VP8X", vp8x)

        writeChunk(body, "ANIM", ByteArray(6)) // fondo transparente, repetir siempre

        for (frame in frames) {
            val single = ByteArrayOutputStream()
            frame.compress(Bitmap.CompressFormat.WEBP_LOSSY, quality, single)
            val data = imageChunks(single.toByteArray())
            val anmf = ByteArrayOutputStream()
            val hdr = ByteArray(16)
            put24(hdr, 6, w - 1)
            put24(hdr, 9, h - 1)
            put24(hdr, 12, frameMs)
            hdr[15] = 0x02 // no mezclar con el cuadro anterior
            anmf.write(hdr)
            anmf.write(data)
            writeChunk(body, "ANMF", anmf.toByteArray())
        }

        val out = ByteArrayOutputStream()
        out.write("RIFF".toByteArray())
        writeLe32(out, 4 + body.size())
        out.write("WEBP".toByteArray())
        body.writeTo(out)
        return out.toByteArray()
    }

    /** De un .webp de un solo cuadro, se queda con los bloques de imagen (ALPH, VP8, VP8L). */
    private fun imageChunks(webp: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var pos = 12
        while (pos + 8 <= webp.size) {
            val fourcc = String(webp, pos, 4, Charsets.US_ASCII)
            val size = (webp[pos + 4].toInt() and 0xff) or
                ((webp[pos + 5].toInt() and 0xff) shl 8) or
                ((webp[pos + 6].toInt() and 0xff) shl 16) or
                ((webp[pos + 7].toInt() and 0xff) shl 24)
            val padded = size + (size and 1)
            if (fourcc == "ALPH" || fourcc == "VP8 " || fourcc == "VP8L") {
                out.write(webp, pos, 8 + padded.coerceAtMost(webp.size - pos - 8))
            }
            pos += 8 + padded
        }
        return out.toByteArray()
    }

    private fun writeChunk(out: ByteArrayOutputStream, fourcc: String, data: ByteArray) {
        out.write(fourcc.toByteArray(Charsets.US_ASCII))
        writeLe32(out, data.size)
        out.write(data)
        if (data.size and 1 == 1) out.write(0)
    }

    private fun writeLe32(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xff); out.write((v shr 8) and 0xff)
        out.write((v shr 16) and 0xff); out.write((v shr 24) and 0xff)
    }

    private fun put24(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xff).toByte()
        b[off + 1] = ((v shr 8) and 0xff).toByte()
        b[off + 2] = ((v shr 16) and 0xff).toByte()
    }
}
