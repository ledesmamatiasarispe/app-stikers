package com.stickerbot.app

import android.graphics.Bitmap

/**
 * Lector de GIF animados (Android no trae uno que dé los cuadros por separado).
 * Arma cada cuadro completo, respetando transparencia, entrelazado y cómo se borra cada cuadro.
 */
object GifDecoder {
    class Info(val width: Int, val height: Int, val delaysMs: IntArray) {
        val frameCount get() = delaysMs.size
        val totalMs get() = delaysMs.sum()
    }

    fun isGif(head: ByteArray) = head.size >= 4 && String(head, 0, 4, Charsets.US_ASCII) == "GIF8"

    /** Tamaño y duración de cada cuadro, sin decodificar las imágenes. */
    fun info(b: ByteArray): Info = parse(b, null)

    /** Llama a [onFrame] con cada cuadro ya compuesto (el mismo Bitmap reusado) y su número. */
    fun decode(b: ByteArray, onFrame: (Bitmap, Int) -> Unit): Info = parse(b, onFrame)

    private fun u16(b: ByteArray, p: Int) = (b[p].toInt() and 0xFF) or ((b[p + 1].toInt() and 0xFF) shl 8)
    private fun u8(b: ByteArray, p: Int) = b[p].toInt() and 0xFF

    private fun table(b: ByteArray, p: Int, n: Int) = IntArray(n) { i ->
        (0xFF shl 24) or (u8(b, p + 3 * i) shl 16) or (u8(b, p + 3 * i + 1) shl 8) or u8(b, p + 3 * i + 2)
    }

    /** Saltea sub-bloques (tamaño + datos, hasta un 0). Devuelve la posición siguiente. */
    private fun skip(b: ByteArray, start: Int): Int {
        var p = start
        while (p < b.size) { val n = u8(b, p); p++; if (n == 0) break; p += n }
        return p
    }

    private fun parse(b: ByteArray, onFrame: ((Bitmap, Int) -> Unit)?): Info {
        if (!isGif(b) || b.size < 13) throw StickerException("Ese GIF está dañado.")
        val w = u16(b, 6); val h = u16(b, 8)
        if (w <= 0 || h <= 0 || w.toLong() * h > 4096L * 4096) throw StickerException("Ese GIF es demasiado grande.")
        val flags = u8(b, 10)
        var p = 13
        var global: IntArray? = null
        if (flags and 0x80 != 0) { val n = 2 shl (flags and 7); global = table(b, p, n); p += 3 * n }

        val delays = ArrayList<Int>()
        var delay = 100; var transparent = -1; var disposal = 0
        val pixels = if (onFrame != null) IntArray(w * h) else null
        val bmp = if (onFrame != null) Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) else null

        loop@ while (p < b.size) {
            when (u8(b, p)) {
                0x21 -> { // extensión
                    val label = u8(b, p + 1); p += 2
                    if (label == 0xF9 && p + 5 <= b.size) {
                        val pf = u8(b, p + 1)
                        disposal = (pf shr 2) and 7
                        val d = u16(b, p + 2)
                        delay = if (d <= 1) 100 else d * 10 // igual que los navegadores
                        transparent = if (pf and 1 != 0) u8(b, p + 4) else -1
                    }
                    p = skip(b, p)
                }
                0x2C -> { // imagen
                    if (p + 10 > b.size) break@loop
                    val ix = u16(b, p + 1); val iy = u16(b, p + 3); val iw = u16(b, p + 5); val ih = u16(b, p + 7)
                    val lf = u8(b, p + 9); p += 10
                    var colors = global
                    if (lf and 0x80 != 0) { val n = 2 shl (lf and 7); colors = table(b, p, n); p += 3 * n }
                    val interlaced = lf and 0x40 != 0
                    val minCode = u8(b, p); p++
                    val dataStart = p
                    p = skip(b, p)
                    delays.add(delay)
                    if (onFrame != null && pixels != null && bmp != null) {
                        val saved = if (disposal == 3) pixels.copyOf() else null
                        val idx = lzw(b, dataStart, p, minCode, iw * ih)
                        val rows = if (interlaced) interlaceOrder(ih) else null
                        val ct = colors ?: IntArray(256) { 0xFF000000.toInt() }
                        for (r in 0 until ih) {
                            val y = iy + (rows?.get(r) ?: r)
                            if (y >= h) continue
                            for (c in 0 until iw) {
                                val x = ix + c
                                if (x >= w) continue
                                val ci = idx[r * iw + c].toInt() and 0xFF
                                if (ci != transparent && ci < ct.size) pixels[y * w + x] = ct[ci]
                            }
                        }
                        bmp.setPixels(pixels, 0, w, 0, 0, w, h)
                        onFrame(bmp, delays.size - 1)
                        when (disposal) {
                            2 -> for (y in iy until minOf(h, iy + ih)) for (x in ix until minOf(w, ix + iw)) pixels[y * w + x] = 0
                            3 -> saved?.copyInto(pixels)
                        }
                    }
                    delay = 100; transparent = -1; disposal = 0
                }
                else -> break@loop // 0x3B (fin) o algo raro
            }
        }
        if (delays.isEmpty()) throw StickerException("Ese GIF no tiene imágenes.")
        return Info(w, h, delays.toIntArray())
    }

    /** Orden de las filas en un GIF entrelazado: de a 8 desde 0, de a 8 desde 4, de a 4 desde 2, de a 2 desde 1. */
    private fun interlaceOrder(h: Int): IntArray {
        val out = IntArray(h); var i = 0
        for ((start, step) in listOf(0 to 8, 4 to 8, 2 to 4, 1 to 2)) {
            var y = start
            while (y < h && i < h) { out[i++] = y; y += step }
        }
        return out
    }

    /** Descompresión LZW de los datos de una imagen (sub-bloques entre [from] y [to]). */
    private fun lzw(b: ByteArray, from: Int, to: Int, minCodeSize: Int, npix: Int): ByteArray {
        val out = ByteArray(npix)
        if (minCodeSize !in 1..11) return out
        val clear = 1 shl minCodeSize
        val eoi = clear + 1
        val prefix = ShortArray(4096)
        val suffix = ByteArray(4096)
        val stack = ByteArray(4097)
        for (i in 0 until clear) suffix[i] = i.toByte()
        var codeSize = minCodeSize + 1
        var codeMask = (1 shl codeSize) - 1
        var avail = clear + 2
        var old = -1
        var first = 0
        var datum = 0; var bits = 0; var op = 0

        // Lector de bytes que salta los encabezados de los sub-bloques.
        var p = from; var left = 0
        fun nextByte(): Int {
            while (left == 0) {
                if (p >= to) return -1
                left = u8(b, p); p++
                if (left == 0) return -1
            }
            left--
            return if (p < b.size) u8(b, p++) else -1
        }

        while (op < npix) {
            while (bits < codeSize) {
                val nb = nextByte()
                if (nb < 0) return out
                datum = datum or (nb shl bits); bits += 8
            }
            var code = datum and codeMask
            datum = datum ushr codeSize; bits -= codeSize
            if (code == clear) {
                codeSize = minCodeSize + 1; codeMask = (1 shl codeSize) - 1; avail = clear + 2; old = -1
                continue
            }
            if (code == eoi) break
            if (old == -1) {
                if (code >= clear) return out
                out[op++] = suffix[code]; old = code; first = code
                continue
            }
            val inCode = code
            var top = 0
            if (code >= avail) { stack[top++] = first.toByte(); code = old }
            while (code >= clear) {
                if (top >= 4096 || code >= 4096) return out
                stack[top++] = suffix[code]; code = prefix[code].toInt()
            }
            first = suffix[code].toInt() and 0xFF
            stack[top++] = first.toByte()
            if (avail < 4096) {
                prefix[avail] = old.toShort(); suffix[avail] = first.toByte(); avail++
                if (avail and codeMask == 0 && avail < 4096) { codeSize++; codeMask += avail }
            }
            old = inCode
            while (top > 0 && op < npix) out[op++] = stack[--top]
        }
        return out
    }
}
