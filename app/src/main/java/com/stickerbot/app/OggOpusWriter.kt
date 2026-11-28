package com.stickerbot.app

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream

/**
 * Escribe un archivo Ogg/Opus como lo hace ffmpeg (el formato que WhatsApp acepta para el sonido
 * de los stickers): cabecera OpusHead, OpusTags, ~1 segundo de audio por página y la última página
 * marcada como fin. El contenedor de Android (MediaMuxer) arma páginas de un solo paquete y no marca
 * el final, y WhatsApp no lo reproduce.
 */
class OggOpusWriter(file: File, private val preSkip: Int = 312) {
    private val out: OutputStream = file.outputStream().buffered()
    private val serial = (System.nanoTime() and 0x7fffffff).toInt()
    private var seq = 0
    private var granule = 0L
    private val pending = ArrayList<ByteArray>()
    private var pendingSamples = 0

    init {
        val head = ByteArrayOutputStream().apply {
            write("OpusHead".toByteArray(Charsets.US_ASCII))
            write(1)                 // versión
            write(1)                 // canales: mono
            le16(this, preSkip)
            le32(this, 48000)        // frecuencia original
            le16(this, 0)            // ganancia
            write(0)                 // mapeo de canales
        }.toByteArray()
        writePage(listOf(head), granule = 0, flags = 0x02)
        val vendor = "BotDeStickers".toByteArray(Charsets.US_ASCII)
        val tags = ByteArrayOutputStream().apply {
            write("OpusTags".toByteArray(Charsets.US_ASCII))
            le32(this, vendor.size); write(vendor)
            le32(this, 0)            // sin comentarios
        }.toByteArray()
        writePage(listOf(tags), granule = 0, flags = 0)
    }

    /** Agrega un paquete Opus (tal como sale del codificador). */
    fun add(packet: ByteArray) {
        if (packet.isEmpty()) return
        pending.add(packet)
        pendingSamples += samplesIn(packet)
        // ~1 segundo por página, y nunca más de 255 segmentos
        val segments = pending.sumOf { it.size / 255 + 1 }
        if (pendingSamples >= 48000 || segments > 200) flush(last = false)
    }

    /** totalSamples: muestras de audio reales (sin el relleno final del codificador). */
    fun close(totalSamples: Long) {
        flush(last = true, endGranule = totalSamples + preSkip)
        out.close()
    }

    private fun flush(last: Boolean, endGranule: Long = Long.MAX_VALUE) {
        if (pending.isEmpty() && !last) return
        granule = minOf(granule + pendingSamples, endGranule)
        writePage(pending.toList(), granule, if (last) 0x04 else 0)
        pending.clear()
        pendingSamples = 0
    }

    private fun writePage(packets: List<ByteArray>, granule: Long, flags: Int) {
        val lacing = ByteArrayOutputStream()
        val body = ByteArrayOutputStream()
        for (p in packets) {
            var n = p.size
            while (n >= 255) { lacing.write(255); n -= 255 }
            lacing.write(n)
            body.write(p)
        }
        val seg = lacing.toByteArray()
        val page = ByteArrayOutputStream().apply {
            write("OggS".toByteArray(Charsets.US_ASCII))
            write(0)                 // versión
            write(flags)
            le64(this, granule)
            le32(this, serial)
            le32(this, seq++)
            le32(this, 0)            // CRC (se completa abajo)
            write(seg.size)
            write(seg)
            write(body.toByteArray())
        }.toByteArray()
        val crc = crc32(page)
        page[22] = (crc and 0xff).toByte(); page[23] = ((crc shr 8) and 0xff).toByte()
        page[24] = ((crc shr 16) and 0xff).toByte(); page[25] = ((crc shr 24) and 0xff).toByte()
        out.write(page)
    }

    companion object {
        /** Cantidad de muestras (a 48 kHz) que hay en un paquete Opus, según su primer byte (TOC). */
        fun samplesIn(packet: ByteArray): Int {
            val toc = packet[0].toInt() and 0xff
            val config = toc shr 3
            val frameSamples = when {
                config < 12 -> intArrayOf(480, 960, 1920, 2880)[config and 3]        // SILK
                config < 16 -> intArrayOf(480, 960)[config and 1]                    // híbrido
                else -> intArrayOf(120, 240, 480, 960)[config and 3]                 // CELT
            }
            val frames = when (toc and 3) {
                0 -> 1
                1, 2 -> 2
                else -> if (packet.size > 1) packet[1].toInt() and 0x3f else 1
            }
            return frameSamples * frames
        }

        private val table = IntArray(256).also { t ->
            for (i in 0 until 256) {
                var r = i shl 24
                repeat(8) { r = if (r and 0x80000000.toInt() != 0) (r shl 1) xor 0x04c11db7 else r shl 1 }
                t[i] = r
            }
        }

        private fun crc32(b: ByteArray): Int {
            var crc = 0
            for (x in b) crc = (crc shl 8) xor table[((crc ushr 24) xor (x.toInt() and 0xff)) and 0xff]
            return crc
        }

        private fun le16(o: ByteArrayOutputStream, v: Int) { o.write(v and 0xff); o.write((v shr 8) and 0xff) }
        private fun le32(o: ByteArrayOutputStream, v: Int) { for (i in 0 until 4) o.write((v shr (8 * i)) and 0xff) }
        private fun le64(o: ByteArrayOutputStream, v: Long) { for (i in 0 until 8) o.write(((v shr (8 * i)) and 0xff).toInt()) }
    }
}
