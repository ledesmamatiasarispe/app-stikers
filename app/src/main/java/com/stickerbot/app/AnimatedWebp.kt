package com.stickerbot.app

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Arma un WebP animado (el formato de los stickers animados de WhatsApp)
 * a partir de cuadros sueltos. Android sabe comprimir un cuadro a WebP pero no
 * sabe armar animaciones, así que el contenedor lo armamos a mano.
 */
object AnimatedWebp {

    /** Lado de los bloques que se comparan entre cuadros (par, para que las posiciones del WebP sean exactas). */
    private const val BLOCK = 16
    /**
     * Diferencia máxima de un canal, y promedio por canal (en décimas), para que un bloque cuente como «no cambió».
     * Con umbrales más altos los bloques que no se actualizan quedan viejos al lado de los que sí,
     * y el video se ve como una cuadrícula.
     */
    private const val MAX_DIFF = 18
    private const val MEAN_DIFF_X10 = 30
    /** Un bloque vecino de uno que cambió se actualiza con mucho menos: así no queda un escalón en el borde. */
    private const val NEIGHBOR_DIFF_X10 = 12
    private const val HARD = Int.MAX_VALUE
    /**
     * Anillo alrededor de lo que cambió que va casi transparente (1/255) en vez de transparente del todo.
     * El compresor de Android pinta de verde lo totalmente transparente, y al reconstruir el color
     * eso mancha el último píxel de cada bloque (líneas oscuras en los bordes). Lo casi transparente lo respeta,
     * así que el borde toma el color de verdad. Par, para que las posiciones del WebP sigan siendo exactas.
     */
    private const val RING = 4

    /** Un pedazo de cuadro listo para comprimir: dónde va, si se mezcla con lo anterior y cuánto dura. */
    class Patch(val x: Int, val y: Int, val bmp: Bitmap, val blend: Boolean, val opaque: Boolean, var ms: Int) {
        val area get() = bmp.width * bmp.height
    }

    /** Arma y comprime en un paso (lo usan las pruebas). */
    fun encode(frames: List<Bitmap>, frameMs: Int, quality: Int, delta: Boolean = true): ByteArray {
        val p = plan(frames, frameMs, delta)
        return try { build(p, frames[0].width, frames[0].height, quality) } finally { release(p) }
    }

    /**
     * Decide qué guardar de cada cuadro: solo los bloques que cambiaron respecto de lo que ya se ve
     * (lo demás queda transparente y se mezcla con el cuadro anterior). Así un video con la cámara quieta
     * entra en mucho menos peso. Los cuadros que no cambian nada alargan al anterior.
     * No depende de la calidad: se arma una vez y se comprime con distintas calidades.
     * delta = false guarda cada cuadro entero.
     */
    fun plan(frames: List<Bitmap>, frameMs: Int, delta: Boolean = true): List<Patch> {
        val w = frames[0].width
        val h = frames[0].height
        val bw = (w + BLOCK - 1) / BLOCK
        val bh = (h + BLOCK - 1) / BLOCK
        val shown = IntArray(w * h) // lo que se ve en pantalla hasta ahora (en colores originales)
        val cur = IntArray(w * h)
        val out = ArrayList<Patch>()
        val changed = BooleanArray(bw * bh)
        val score = IntArray(bw * bh)

        for ((n, frame) in frames.withIndex()) {
            frame.getPixels(cur, 0, w, 0, 0, w, h)
            if (n == 0 || !delta) {
                out += Patch(0, 0, Bitmap.createBitmap(cur, w, h, Bitmap.Config.ARGB_8888), false, opaque(cur), frameMs)
                System.arraycopy(cur, 0, shown, 0, cur.size)
                continue
            }
            // Qué bloques cambiaron
            for (by in 0 until bh) for (bx in 0 until bw) {
                val s = blockDiff(cur, shown, w, h, bx, by)
                score[by * bw + bx] = s
                changed[by * bw + bx] = s > MEAN_DIFF_X10
            }
            // Los vecinos de un bloque que cambió se actualizan con un umbral más bajo (una sola vuelta, para no inundar).
            val core = changed.copyOf()
            for (by in 0 until bh) for (bx in 0 until bw) {
                val i = by * bw + bx
                if (core[i] || score[i] <= NEIGHBOR_DIFF_X10) continue
                if ((bx > 0 && core[i - 1]) || (bx < bw - 1 && core[i + 1]) ||
                    (by > 0 && core[i - bw]) || (by < bh - 1 && core[i + bw])) changed[i] = true
            }
            var count = 0; var minX = bw; var minY = bh; var maxX = -1; var maxY = -1
            for (by in 0 until bh) for (bx in 0 until bw) if (changed[by * bw + bx]) {
                count++; minX = min(minX, bx); minY = min(minY, by); maxX = max(maxX, bx); maxY = max(maxY, by)
            }
            if (count == 0) { out.last().ms += frameMs; continue } // igual al anterior: se alarga ese
            // Mezclar solo sirve si lo que cambia es opaco; si no, el rectángulo reemplaza todo lo que hay debajo.
            var changedOpaque = true
            loop@ for (by in minY..maxY) for (bx in minX..maxX) if (changed[by * bw + bx]) {
                for (yy in by * BLOCK until min(h, (by + 1) * BLOCK)) for (xx in bx * BLOCK until min(w, (bx + 1) * BLOCK))
                    if (cur[yy * w + xx] ushr 24 != 0xff) { changedOpaque = false; break@loop }
            }
            val blend = changedOpaque && count < bw * bh * 85 / 100
            val ring = if (blend) RING else 0
            val rx = max(0, minX * BLOCK - ring); val ry = max(0, minY * BLOCK - ring)
            val rw = min(w, (maxX + 1) * BLOCK + ring) - rx; val rh = min(h, (maxY + 1) * BLOCK + ring) - ry
            val pix = IntArray(rw * rh)
            for (yy in 0 until rh) for (xx in 0 until rw) {
                val gx = rx + xx; val gy = ry + yy
                val take = !blend || changed[(gy / BLOCK) * bw + gx / BLOCK]
                // Lo que no cambió queda transparente con su color de verdad debajo; cerca de lo que cambió, casi transparente.
                val rgb = cur[gy * w + gx] and 0x00ffffff
                pix[yy * rw + xx] = when {
                    take -> cur[gy * w + gx]
                    nearChanged(changed, bw, bh, gx, gy) -> rgb or 0x01000000
                    else -> rgb
                }
                if (take) shown[gy * w + gx] = cur[gy * w + gx] // lo que pasa a verse
            }
            out += Patch(rx, ry, unpremultiplied(pix, rw, rh), blend, !blend && opaque(pix), frameMs)
        }
        return out
    }

    fun release(p: List<Patch>) = p.forEach { it.bmp.recycle() }

    /** Cuánto pesaría con esta calidad, comprimiendo solo una muestra de los pedazos (rápido). */
    fun estimate(p: List<Patch>, quality: Int, sample: Int = 16): Long {
        if (p.size <= sample) return p.sumOf { compress(it.bmp, quality, it.opaque).size.toLong() + 24 } + 30
        val idx = (0 until sample).map { it * p.size / sample }.distinct()
        val bytes = idx.sumOf { compress(p[it].bmp, quality, p[it].opaque).size.toLong() }
        val area = idx.sumOf { p[it].area.toLong() }.coerceAtLeast(1)
        val total = p.sumOf { it.area.toLong() }
        return bytes * total / area + p.size * 24L + 30
    }

    /** Comprime los pedazos con esta calidad y arma el archivo. */
    fun build(p: List<Patch>, w: Int, h: Int, quality: Int): ByteArray {
        val body = ByteArrayOutputStream()
        val vp8x = ByteArray(10)
        vp8x[0] = (0x10 or 0x02).toByte() // tiene transparencia + es animación
        put24(vp8x, 4, w - 1)
        put24(vp8x, 7, h - 1)
        writeChunk(body, "VP8X", vp8x)
        writeChunk(body, "ANIM", ByteArray(6)) // fondo transparente, repetir siempre
        for (f in p) {
            val anmf = ByteArrayOutputStream()
            val hdr = ByteArray(16)
            put24(hdr, 0, f.x / 2)
            put24(hdr, 3, f.y / 2)
            put24(hdr, 6, f.bmp.width - 1)
            put24(hdr, 9, f.bmp.height - 1)
            put24(hdr, 12, f.ms)
            hdr[15] = if (f.blend) 0x00 else 0x02 // 0 = mezclar con lo anterior, 2 = reemplazar
            anmf.write(hdr)
            anmf.write(compress(f.bmp, quality, f.opaque))
            writeChunk(body, "ANMF", anmf.toByteArray())
        }
        val res = ByteArrayOutputStream()
        res.write("RIFF".toByteArray())
        writeLe32(res, 4 + body.size())
        res.write("WEBP".toByteArray())
        body.writeTo(res)
        return res.toByteArray()
    }

    private fun opaque(p: IntArray): Boolean { for (v in p) if (v ushr 24 != 0xff) return false; return true }

    private fun compress(bmp: Bitmap, quality: Int, opaque: Boolean): ByteArray {
        val b = if (opaque && bmp.hasAlpha()) bmp.copy(Bitmap.Config.ARGB_8888, true).apply { setHasAlpha(false) } else bmp
        val single = ByteArrayOutputStream()
        b.compress(Bitmap.CompressFormat.WEBP_LOSSY, quality, single)
        if (b !== bmp) b.recycle()
        return imageChunks(single.toByteArray())
    }

    /** Si hay un bloque que cambió a menos de RING píxeles. */
    private fun nearChanged(changed: BooleanArray, bw: Int, bh: Int, x: Int, y: Int): Boolean {
        val bx0 = max(0, x - RING) / BLOCK; val bx1 = min(bw * BLOCK - 1, x + RING) / BLOCK
        val by0 = max(0, y - RING) / BLOCK; val by1 = min(bh * BLOCK - 1, y + RING) / BLOCK
        for (by in by0..by1) for (bx in bx0..bx1) if (changed[by * bw + bx]) return true
        return false
    }

    /**
     * Bitmap que guarda el color tal cual aunque el píxel sea transparente. Uno normal (premultiplicado)
     * convierte en negro todo lo transparente.
     */
    private fun unpremultiplied(pix: IntArray, w: Int, h: Int): Bitmap =
        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            isPremultiplied = false
            setPixels(pix, 0, w, 0, 0, w, h)
        }

    /** Cuánto cambió un bloque: diferencia promedio por canal en décimas, o HARD si algún píxel cambió mucho. */
    private fun blockDiff(cur: IntArray, shown: IntArray, w: Int, h: Int, bx: Int, by: Int): Int {
        var sum = 0L; var n = 0
        for (y in by * BLOCK until min(h, (by + 1) * BLOCK)) {
            var i = y * w + bx * BLOCK
            val end = y * w + min(w, (bx + 1) * BLOCK)
            while (i < end) {
                val a = cur[i]; val b = shown[i]
                if (a != b) {
                    val da = abs((a ushr 24) - (b ushr 24))
                    val dr = abs(((a shr 16) and 0xff) - ((b shr 16) and 0xff))
                    val dg = abs(((a shr 8) and 0xff) - ((b shr 8) and 0xff))
                    val db = abs((a and 0xff) - (b and 0xff))
                    if (da > 0 || dr > MAX_DIFF || dg > MAX_DIFF || db > MAX_DIFF) return HARD
                    sum += dr + dg + db
                }
                n++; i++
            }
        }
        return (sum * 10 / (n.toLong() * 3).coerceAtLeast(1)).toInt()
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
