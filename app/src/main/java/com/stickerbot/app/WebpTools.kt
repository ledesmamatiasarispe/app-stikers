package com.stickerbot.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import java.io.ByteArrayOutputStream

/** Herramientas para WebP animados (los stickers animados de WhatsApp). */
object WebpTools {

    private class Chunk(val id: String, val data: ByteArray, val raw: ByteArray)

    private fun le32(b: ByteArray, o: Int) = (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8) or
        ((b[o + 2].toInt() and 0xff) shl 16) or ((b[o + 3].toInt() and 0xff) shl 24)
    private fun le24(b: ByteArray, o: Int) = (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8) or
        ((b[o + 2].toInt() and 0xff) shl 16)

    private fun chunks(b: ByteArray, from: Int = 12, to: Int = b.size): List<Chunk>? {
        val out = ArrayList<Chunk>()
        var pos = from
        while (pos + 8 <= to) {
            val id = String(b, pos, 4, Charsets.US_ASCII)
            val size = le32(b, pos + 4)
            if (size < 0 || pos + 8 + size > to) return null
            val padded = size + (size and 1)
            val end = minOf(pos + 8 + padded, to)
            out.add(Chunk(id, b.copyOfRange(pos + 8, pos + 8 + size), b.copyOfRange(pos, end)))
            pos += 8 + padded
        }
        return out
    }

    fun isWebp(b: ByteArray) = b.size > 12 && String(b, 0, 4, Charsets.US_ASCII) == "RIFF" &&
        String(b, 8, 4, Charsets.US_ASCII) == "WEBP"

    fun isAnimated(b: ByteArray) = isWebp(b) && (chunks(b)?.any { it.id == "ANMF" } ?: false)

    /** Duración total de la animación en ms (0 si no es animado). */
    fun durationMs(b: ByteArray): Int = chunks(b)?.filter { it.id == "ANMF" }?.sumOf { le24(it.data, 12) } ?: 0

    /**
     * Repite los cuadros tal cual (sin perder calidad) hasta durar al menos targetMs.
     * WhatsApp corta la animación cuando termina aunque el sonido siga, por eso hace falta.
     */
    fun loop(b: ByteArray, targetMs: Long): ByteArray? {
        val all = chunks(b) ?: return null
        val frames = all.filter { it.id == "ANMF" }
        val dur = frames.sumOf { le24(it.data, 12) }
        if (frames.isEmpty() || dur <= 0) return null
        val firstFrame = all.indexOfFirst { it.id == "ANMF" }
        val head = all.subList(0, firstFrame).map { c ->
            if (c.id == "ANIM") c.raw.copyOf().also { it[8 + 4] = 0; it[8 + 5] = 0 } else c.raw // repetir siempre
        }
        val tail = all.subList(all.indexOfLast { it.id == "ANMF" } + 1, all.size).map { it.raw }
        val times = maxOf(1, Math.ceil(targetMs.toDouble() / dur).toInt())
        val body = ByteArrayOutputStream()
        head.forEach { body.write(it) }
        repeat(times) { frames.forEach { f -> body.write(f.raw) } }
        tail.forEach { body.write(it) }
        val out = ByteArrayOutputStream()
        out.write("RIFF".toByteArray())
        val n = body.size() + 4
        out.write(n and 0xff); out.write((n shr 8) and 0xff); out.write((n shr 16) and 0xff); out.write((n shr 24) and 0xff)
        out.write("WEBP".toByteArray())
        body.writeTo(out)
        return out.toByteArray()
    }

    /**
     * Guarda dentro del sticker los datos que WhatsApp muestra en la ventana que se abre al tocarlo:
     * nombre del paquete (title) y autor (author). Van en un bloque EXIF con un JSON, como los stickers de las apps
     * de stickers. Si el sticker ya traía datos, se reemplazan. Devuelve null si no es un WebP con VP8X.
     */
    fun withInfo(b: ByteArray, title: String, author: String): ByteArray? {
        val all = chunks(b)?.filter { it.id != "EXIF" } ?: return null
        val vp8x = all.firstOrNull { it.id == "VP8X" } ?: return null
        val json = org.json.JSONObject()
            .put("sticker-pack-id", java.util.UUID.randomUUID().toString())
            .put("sticker-pack-name", title)
            .put("sticker-pack-publisher", author)
            .put("emojis", org.json.JSONArray())
            .toString().toByteArray(Charsets.UTF_8)
        // TIFF mínimo (little endian) con una sola entrada: etiqueta 0x5741, tipo 7 (bytes), el JSON desde el byte 22.
        val exif = ByteArrayOutputStream()
        exif.write(byteArrayOf(0x49, 0x49, 0x2A, 0x00, 0x08, 0x00, 0x00, 0x00, 0x01, 0x00, 0x41, 0x57, 0x07, 0x00))
        val n = json.size
        exif.write(n and 0xff); exif.write((n shr 8) and 0xff); exif.write((n shr 16) and 0xff); exif.write((n shr 24) and 0xff)
        exif.write(byteArrayOf(0x16, 0x00, 0x00, 0x00))
        exif.write(json)
        val body = ByteArrayOutputStream()
        for (c in all) {
            if (c === vp8x) {
                val d = c.data.copyOf(); d[0] = (d[0].toInt() or 0x08).toByte() // avisa que hay EXIF
                writeChunk(body, "VP8X", d)
            } else body.write(c.raw)
        }
        writeChunk(body, "EXIF", exif.toByteArray())
        val out = ByteArrayOutputStream()
        out.write("RIFF".toByteArray())
        val size = body.size() + 4
        out.write(size and 0xff); out.write((size shr 8) and 0xff); out.write((size shr 16) and 0xff); out.write((size shr 24) and 0xff)
        out.write("WEBP".toByteArray())
        body.writeTo(out)
        return out.toByteArray()
    }

    /** Lee el JSON de datos del sticker (nombre del paquete, autor), o null si no tiene. */
    fun info(b: ByteArray): org.json.JSONObject? {
        val exif = chunks(b)?.firstOrNull { it.id == "EXIF" }?.data ?: return null
        val start = exif.indexOf('{'.code.toByte()).takeIf { it >= 0 } ?: return null
        return runCatching { org.json.JSONObject(String(exif, start, exif.size - start, Charsets.UTF_8)) }.getOrNull()
    }

    /** Decodifica todos los cuadros completos de un WebP animado: lista de (imagen, duración ms). */
    fun decodeFrames(b: ByteArray): List<Pair<Bitmap, Int>> {
        val all = chunks(b) ?: throw StickerException("No pude leer ese sticker.")
        val vp8x = all.firstOrNull { it.id == "VP8X" } ?: throw StickerException("No pude leer ese sticker.")
        val cw = le24(vp8x.data, 4) + 1
        val ch = le24(vp8x.data, 7) + 1
        val canvasBmp = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(canvasBmp)
        val clear = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR) }
        val src = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC) }
        val over = Paint()
        val out = ArrayList<Pair<Bitmap, Int>>()
        var disposeRect: android.graphics.Rect? = null
        for (f in all.filter { it.id == "ANMF" }) {
            val d = f.data
            val x = le24(d, 0) * 2
            val y = le24(d, 3) * 2
            val w = le24(d, 6) + 1
            val h = le24(d, 9) + 1
            val dur = le24(d, 12)
            val flags = d[15].toInt()
            val noBlend = flags and 0x02 != 0
            val dispose = flags and 0x01 != 0
            disposeRect?.let { canvas.drawRect(it, clear) }
            val frameBmp = decodeStill(d.copyOfRange(16, d.size), w, h)
                ?: throw StickerException("No pude leer un cuadro de ese sticker.")
            canvas.drawBitmap(frameBmp, x.toFloat(), y.toFloat(), if (noBlend) src else over)
            frameBmp.recycle()
            out.add(canvasBmp.copy(Bitmap.Config.ARGB_8888, false) to maxOf(dur, 20))
            disposeRect = if (dispose) android.graphics.Rect(x, y, x + w, y + h) else null
        }
        canvasBmp.recycle()
        return out
    }

    /** Arma un WebP de un solo cuadro con los bloques de un ANMF y lo decodifica. */
    private fun decodeStill(frameData: ByteArray, w: Int, h: Int): Bitmap? {
        val inner = chunks(frameData, 0, frameData.size) ?: return null
        val hasAlpha = inner.any { it.id == "ALPH" }
        val body = ByteArrayOutputStream()
        if (hasAlpha) {
            val vp8x = ByteArray(10)
            vp8x[0] = 0x10
            put24(vp8x, 4, w - 1); put24(vp8x, 7, h - 1)
            writeChunk(body, "VP8X", vp8x)
        }
        inner.filter { it.id == "ALPH" || it.id == "VP8 " || it.id == "VP8L" }.forEach { body.write(it.raw) }
        val file = ByteArrayOutputStream()
        file.write("RIFF".toByteArray())
        val n = body.size() + 4
        file.write(n and 0xff); file.write((n shr 8) and 0xff); file.write((n shr 16) and 0xff); file.write((n shr 24) and 0xff)
        file.write("WEBP".toByteArray())
        body.writeTo(file)
        val bytes = file.toByteArray()
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inPremultiplied = true
        })
    }

    private fun writeChunk(out: ByteArrayOutputStream, id: String, data: ByteArray) {
        out.write(id.toByteArray(Charsets.US_ASCII))
        val n = data.size
        out.write(n and 0xff); out.write((n shr 8) and 0xff); out.write((n shr 16) and 0xff); out.write((n shr 24) and 0xff)
        out.write(data)
        if (n and 1 == 1) out.write(0)
    }

    private fun put24(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xff).toByte(); b[off + 1] = ((v shr 8) and 0xff).toByte(); b[off + 2] = ((v shr 16) and 0xff).toByte()
    }
}
