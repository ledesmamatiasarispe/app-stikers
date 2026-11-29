package com.stickerbot.app

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToInt

/** Sonido en memoria: muestras de 16 bits, mono, 48 kHz. */
class Pcm(val samples: ShortArray) {
    val durationMs: Long get() = samples.size * 1000L / RATE
    companion object { const val RATE = 48000 }
}

object Audio {

    /** Duración del sonido de un archivo en ms (0 si no tiene sonido). */
    fun durationMs(file: File): Long {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(file.path)
            val t = audioTrack(ex) ?: return 0
            val f = ex.getTrackFormat(t)
            if (f.containsKey(MediaFormat.KEY_DURATION)) f.getLong(MediaFormat.KEY_DURATION) / 1000 else 0
        } catch (e: Exception) { 0 } finally { ex.release() }
    }

    fun hasAudio(file: File): Boolean {
        val ex = MediaExtractor()
        return try { ex.setDataSource(file.path); audioTrack(ex) != null } catch (e: Exception) { false } finally { ex.release() }
    }

    private fun audioTrack(ex: MediaExtractor): Int? =
        (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }

    /** Decodifica [startMs, startMs+maxMs) del sonido a PCM mono 48 kHz. */
    fun decode(file: File, startMs: Long = 0, maxMs: Long = Long.MAX_VALUE / 4): Pcm {
        val ex = MediaExtractor()
        ex.setDataSource(file.path)
        val track = audioTrack(ex) ?: run { ex.release(); throw StickerException("No encontré sonido en ese archivo.") }
        val format = ex.getTrackFormat(track)
        ex.selectTrack(track)
        val startUs = startMs * 1000
        val endUs = if (maxMs >= Long.MAX_VALUE / 8) Long.MAX_VALUE else (startMs + maxMs) * 1000
        if (startUs > 0) ex.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(format, null, null, 0)
        codec.start()
        var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val mono = ShortBuilder()
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        try {
            while (!outputDone) {
                if (!inputDone) {
                    val i = codec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val buf = codec.getInputBuffer(i)!!
                        val n = ex.readSampleData(buf, 0)
                        if (n < 0 || ex.sampleTime > endUs) {
                            codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(i, 0, n, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        rate = codec.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = codec.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                    o >= 0 -> {
                        val buf = codec.getOutputBuffer(o)!!.order(ByteOrder.LITTLE_ENDIAN)
                        buf.position(info.offset); buf.limit(info.offset + info.size)
                        val sb = buf.asShortBuffer()
                        val frames = sb.remaining() / channels
                        // recorte exacto al inicio pedido
                        val skip = if (info.presentationTimeUs < startUs)
                            minOf(frames.toLong(), (startUs - info.presentationTimeUs) * rate / 1_000_000).toInt() else 0
                        for (f in skip until frames) {
                            var sum = 0
                            for (c in 0 until channels) sum += sb.get(f * channels + c)
                            mono.add((sum / channels).toShort())
                        }
                        codec.releaseOutputBuffer(o, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                        if (info.presentationTimeUs > endUs) outputDone = true
                    }
                }
            }
        } finally {
            codec.stop(); codec.release(); ex.release()
        }
        var out = resample(mono.toArray(), rate)
        if (maxMs < Long.MAX_VALUE / 8) {
            val want = (maxMs * Pcm.RATE / 1000).toInt()
            if (out.size > want) out = out.copyOf(want)
        }
        return Pcm(out)
    }

    private fun resample(s: ShortArray, from: Int): ShortArray {
        if (from == Pcm.RATE || s.isEmpty()) return s
        val n = (s.size.toLong() * Pcm.RATE / from).toInt()
        val out = ShortArray(n)
        val step = from.toDouble() / Pcm.RATE
        for (i in 0 until n) {
            val p = i * step
            val a = p.toInt().coerceAtMost(s.size - 1)
            val b = (a + 1).coerceAtMost(s.size - 1)
            val t = p - a
            out[i] = (s[a] * (1 - t) + s[b] * t).roundToInt().toShort()
        }
        return out
    }

    /** Deja el sonido exactamente de lengthMs: lo repite (repeat) o lo rellena con silencio. */
    fun fit(p: Pcm, lengthMs: Long, repeat: Boolean): Pcm {
        val want = (lengthMs * Pcm.RATE / 1000).toInt()
        if (p.samples.isEmpty()) return Pcm(ShortArray(want))
        val out = ShortArray(want)
        for (i in 0 until want) out[i] = if (repeat) p.samples[i % p.samples.size] else if (i < p.samples.size) p.samples[i] else 0
        return Pcm(out)
    }

    fun isSilent(p: Pcm): Boolean = p.samples.none { abs(it.toInt()) >= 300 }

    /** 64 barras 0-100 que WhatsApp dibuja como forma de onda. */
    fun waveform(p: Pcm): ByteArray {
        val bars = DoubleArray(64)
        val per = maxOf(1, p.samples.size / 64)
        for (b in 0 until 64) {
            var sum = 0.0; var n = 0
            var i = b * per
            while (i < minOf(p.samples.size, (b + 1) * per)) { sum += abs(p.samples[i].toInt()); n++; i++ }
            bars[b] = if (n > 0) sum / n else 0.0
        }
        val peak = bars.maxOrNull()?.takeIf { it > 0 } ?: 1.0
        return ByteArray(64) { (bars[it] / peak * 100).roundToInt().toByte() }
    }

    /** Codifica a Ogg/Opus mono (el formato de las notas de voz de WhatsApp). */
    fun encodeOgg(p: Pcm, out: File) {
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, Pcm.RATE, 1)
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, 128_000) // lo máximo que WhatsApp reprodujo en las pruebas (160k ya no)
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        out.delete()
        val packets = ArrayList<ByteArray>()
        var preSkip = 312
        var pos = 0
        var inputDone = false
        val info = MediaCodec.BufferInfo()
        try {
            while (true) {
                if (!inputDone) {
                    val i = codec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val buf = codec.getInputBuffer(i)!!.order(ByteOrder.LITTLE_ENDIAN)
                        val n = minOf(buf.remaining() / 2, p.samples.size - pos, 960 * 4)
                        val pts = pos * 1_000_000L / Pcm.RATE
                        if (n <= 0) {
                            codec.queueInputBuffer(i, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            buf.asShortBuffer().put(p.samples, pos, n)
                            codec.queueInputBuffer(i, 0, n * 2, pts, 0)
                            pos += n
                        }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 10_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    // csd-1: retardo inicial del codificador en nanosegundos
                    codec.outputFormat.getByteBuffer("csd-1")?.let { b ->
                        val ns = b.order(ByteOrder.LITTLE_ENDIAN).getLong(0)
                        if (ns in 1..200_000_000) preSkip = (ns * 48_000 / 1_000_000_000).toInt()
                    }
                } else if (o >= 0) {
                    val buf = codec.getOutputBuffer(o)!!
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                        val bytes = ByteArray(info.size)
                        buf.position(info.offset); buf.get(bytes)
                        packets.add(bytes)
                    }
                    codec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        } finally {
            codec.stop(); codec.release()
        }
        val w = OggOpusWriter(out, preSkip)
        packets.forEach { w.add(it) }
        w.close(p.samples.size.toLong())
    }

    private class ShortBuilder {
        private var a = ShortArray(48000)
        private var n = 0
        fun add(v: Short) { if (n == a.size) a = a.copyOf(a.size * 2); a[n++] = v }
        fun toArray() = a.copyOf(n)
    }
}
