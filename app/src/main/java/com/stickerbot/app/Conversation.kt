package com.stickerbot.app

import java.io.File
import java.text.Normalizer
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * La conversación del bot en el chat propio. Mismo formato que la versión de la computadora:
 * qué recibió + pregunta + opciones numeradas (una por línea) + "O escribí cancelar."
 *
 *   1. Video / link de TikTok / sticker → ¿Qué sonido le pongo?
 *   2. El sticker dura, por defecto, lo que dura el video (hasta 1 minuto). Según el sonido:
 *      corto → una vez / repetido hasta completar el video;
 *      largo → lo que dura el video / todo el audio / desde qué segundo (+ cuántos segundos) / varios stickers seguidos.
 *   3. Tras un sticker de sonido largo: ajustes "desde 8" / "dura 3".
 */
class Conversation(private val io: IO, private val workRoot: File, private val processDir: File) {

    /** Lo que la conversación necesita del resto de la app. */
    interface IO {
        fun reply(text: String)
        fun sendSticker(s: SoundSticker)
        fun download(id: String, dest: File)
        /** Descarga un link de TikTok; null si la app no puede (todavía). */
        fun downloadLink(url: String, dest: File)
        fun log(msg: String)
    }

    /** Mensaje del dueño en su chat consigo mismo. kind: texto, video, audio, sticker, imagen. */
    data class Incoming(val kind: String, val id: String, val text: String)

    private class Opt(val id: String, val label: String)
    private class Sound(val file: File?, val ms: Long, val own: Boolean = false, val fromVideo: Boolean = false)
    private class Session(val work: File, val kind: String) {
        lateinit var visual: File
        var visualHasSound = false
        var visualMs = 0L // duración del video principal (0 si es sticker)
        var part = MAX // cuánto dura cada sticker al cortar un sonido largo
        var step = ""
        var options: List<Opt> = emptyList()
        var sound: Sound? = null
        var cutStart = 0L
        var cutLength = MAX
        var adjustTold = false
        var made = false // ya salió un sticker: lo que llegue después empieza otro proceso
        val extras = ArrayList<Pair<String, File>>() // lo demás que mandó en este proceso
        var lastActivity = System.currentTimeMillis()
    }

    private var s: Session? = null

    companion object {
        const val MAX = StickerMaker.MAX_MS
        const val MAX_MANY = 10
        const val MAX_EXTRAS = 12
        const val SESSION_MS = 15 * 60 * 1000L
        private const val MARGIN = 400L
        /** Sticker con un sonido corto: «repetido» lo lleva hasta acá. */
        private const val STICKER_REPEAT = 5000L
        private const val CANCEL_HINT = "O escribí cancelar."

        val HELP = listOf(
            "Bot de stickers con sonido.",
            "Mandame en este chat:",
            "• un video, o un link de TikTok, o",
            "• un sticker.",
            "Después te pregunto qué sonido ponerle y cómo usarlo. Respondé siempre con el número de la opción.",
            "Atajo: cuando te pida un sonido, podés mandarme directamente el audio o la nota de voz.",
            "Si mandás varios videos, stickers o audios seguidos, el primero es el principal y los demás quedan juntos para combinarlos en el editor de la app.",
            "Cada sticker dura lo que el video, hasta 1 minuto como máximo.",
            "Escribí cancelar para empezar de nuevo.",
        ).joinToString("\n")

        private val HELLO = setOf("hola", "ayuda", "menu", "bot", "sticker", "stickers", "que hago", "como funciona")
        private val CANCEL = setOf("cancelar", "cancela", "cancelado", "basta", "salir")

        fun plain(t: String): String = Normalizer.normalize(t.lowercase(), Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "").replace(Regex("[^a-z0-9:,. ]"), "").trim()
        private fun word(t: String) = plain(t).replace(Regex("[:,.]"), "")

        fun tiktokLink(text: String): String? {
            val m = Regex("(?:https?://)?(?:[\\w-]+\\.)*tiktok\\.com/\\S+", RegexOption.IGNORE_CASE).find(text) ?: return null
            return if (m.value.startsWith("http", true)) m.value else "https://${m.value}"
        }

        fun optionNumber(text: String): Int? {
            val t = word(text)
            mapOf("uno" to 1, "una" to 1, "dos" to 2, "tres" to 3, "cuatro" to 4)[t]?.let { return it }
            return Regex("^(?:opcion\\s+|la\\s+)?(\\d)$").find(t)?.groupValues?.get(1)?.toInt()
        }

        /** "12", "3,5", "1:05", "segundo 12", "desde el 7", "principio" → milisegundos. */
        fun parseSeconds(text: String): Long? {
            val t = plain(text)
            if (t.isEmpty() || t.length > 40) return null
            if (Regex("^(desde )?(el )?(principio|inicio|comienzo|cero)$").matches(t)) return 0
            Regex("^(?:(?:desde|en)\\s+)?(?:el\\s+)?(?:minuto\\s+)?(\\d{1,3}):(\\d{1,2}(?:[.,]\\d+)?)$").find(t)?.let {
                return ((it.groupValues[1].toDouble() * 60 + it.groupValues[2].replace(',', '.').toDouble()) * 1000).roundToLong()
            }
            Regex("^(?:(?:desde|en|dura|que dure|duracion)\\s+)?(?:el\\s+|de\\s+)?(?:segundo\\s+)?(\\d{1,4}(?:[.,]\\d+)?)(?:\\s*(?:s|seg|segundos?))?$").find(t)?.let {
                return (it.groupValues[1].replace(',', '.').toDouble() * 1000).roundToLong()
            }
            return null
        }

        /** "desde 8" → (8000, null); "dura 3" → (null, 3000). */
        fun parseAdjust(text: String): Pair<Long?, Long?>? {
            val t = plain(text)
            Regex("^(?:que\\s+)?dur(?:e|a|acion)\\s+(?:de\\s+)?(.+)$").find(t)?.let { m ->
                return parseSeconds(m.groupValues[1])?.let { null to it }
            }
            Regex("^(?:desde|empieza en|empezar en|inicio)\\s+(.+)$").find(t)?.let { m ->
                return parseSeconds(m.groupValues[1])?.let { it to null }
            }
            return null
        }

        fun fmt(ms: Long): String {
            val secs = ms / 1000.0
            if (secs < 60) {
                val n = (Math.round(secs * 10) / 10.0).let { if (it == floor(it)) it.toLong().toString() else it.toString().replace('.', ',') }
                return "$n ${if (n == "1") "segundo" else "segundos"}"
            }
            val min = (secs / 60).toInt(); val s = Math.round(secs % 60)
            return "$min ${if (min == 1) "minuto" else "minutos"}${if (s > 0) " y $s segundos" else ""}"
        }

        fun countParts(ms: Long, part: Long = MAX) = max(1, (ms / part).toInt() + if (ms % part >= 1000) 1 else 0)
        private val MAX_SEC = (MAX / 1000).toInt()
        private val TOO_LONG = "Tiene que ser un número del 1 al $MAX_SEC. ${fmt(MAX).replaceFirstChar { it.uppercase() }} es el máximo." 

        private fun menu(intro: String, question: String, options: List<Opt>) =
            (listOf(intro, question) + options.mapIndexed { i, o -> "${i + 1}. ${o.label}" } + CANCEL_HINT).joinToString("\n")
    }

    // ---------- ¿El mensaje es para el bot? ----------

    /** Lo que no es para el bot (notas, fotos sueltas…) se ignora en silencio. */
    fun wants(m: Incoming): Boolean {
        expireIfOld()
        if (m.kind == "video" || m.kind == "sticker") return true
        if (m.kind == "texto" && (tiktokLink(m.text) != null || word(m.text) in HELLO)) return true
        val s = s ?: return false
        if (m.kind == "audio") return true
        if (m.kind != "texto") return false
        if (word(m.text) in CANCEL) return true
        return when (s.step) {
            "sonido", "corto", "largo" -> optionNumber(m.text) != null
            "desde", "dura" -> parseSeconds(m.text) != null
            "ajustar" -> parseAdjust(m.text) != null
            else -> false
        }
    }

    private fun expireIfOld() {
        val cur = s ?: return
        if (System.currentTimeMillis() - cur.lastActivity > SESSION_MS) end()
    }

    private fun end() {
        s?.work?.deleteRecursively()
        s = null
        ProcessStore.setActive(processDir, false) // queda como «último proceso» para editarlo en la app
    }

    /** La app terminó el proceso desde el editor: el bot deja de esperar respuesta. */
    fun finishedInApp() { if (s != null) end() }

    /** Guarda el proceso actual para que la app lo pueda abrir en el editor. */
    private fun snapshot(ss: Session, start: Long = ss.cutStart, length: Long = ss.cutLength, repeat: Boolean = false) {
        try {
            val snd = ss.sound
            val visualMs = if (ss.kind == "video") StickerMaker.videoDurationMs(ss.visual) else 0
            val parts = ArrayList<String>()
            parts += if (ss.kind == "video") "Video de ${fmt(visualMs)}" else "Sticker"
            parts += when {
                snd == null -> "todavía sin sonido elegido"
                snd.own -> "con su propio sonido"
                snd.fromVideo -> "con el sonido de otro video, de ${fmt(snd.ms)}"
                else -> "con un audio de ${fmt(snd.ms)}"
            }
            if (snd != null && (start > 0 || length < MAX)) parts += "desde el segundo ${fmt(start).removeSuffix(" segundos").removeSuffix(" segundo")}, dura ${fmt(length)}"
            if (repeat) parts += "repetido"
            if (ss.extras.isNotEmpty()) parts += "y ${ss.extras.size} ${if (ss.extras.size == 1) "cosa más" else "cosas más"} para combinar"
            ProcessStore.save(processDir, ss.kind, ss.visual, ss.visualHasSound, snd?.own == true, snd?.file,
                snd?.ms ?: 0, start, length, repeat, parts.joinToString(", ") + ".", active = true, extras = ss.extras)
        } catch (e: Exception) { io.log("No pude guardar el proceso: ${e.message}") }
    }

    private fun begin(kind: String): Session {
        end()
        val work = File(workRoot, "s-${System.nanoTime()}").apply { mkdirs() }
        return Session(work, kind).also { s = it }
    }

    // ---------- Entrada ----------

    fun handle(m: Incoming) {
        val cur = s
        cur?.lastActivity = System.currentTimeMillis()
        val link = if (m.kind == "texto") tiktokLink(m.text) else null

        if (cur != null && m.kind == "texto" && word(m.text) in CANCEL) {
            end()
            ProcessStore.clear(processDir)
            io.reply("Listo, cancelado. Cuando quieras, mandame otro video o sticker.")
            return
        }

        // Video o link pedido como fuente de sonido.
        if (cur != null && cur.step == "esperaVideo" && (m.kind == "video" || link != null)) {
            val f = File(cur.work, "sonido-${System.nanoTime()}")
            try { fetchVideo(m, link, f) } catch (e: Exception) {
                io.log("Error: ${e.message}")
                val why = if (e is StickerException) e.message else "No pude ${if (link != null) "descargar" else "abrir"} ese video."
                io.reply("$why Mandame otro. $CANCEL_HINT"); return
            }
            if (!audible(f)) { io.reply("Ese video no tiene sonido. Mandame otro. $CANCEL_HINT"); return }
            useSound(cur, Sound(f, Audio.durationMs(f), fromVideo = true)); return
        }

        // Mientras no salió el sticker, lo que llega se suma al proceso (el primero sigue siendo el principal).
        if (cur != null && !cur.made && (m.kind == "video" || m.kind == "sticker" || link != null ||
                    (m.kind == "audio" && cur.sound != null))) {
            addExtra(cur, m, link); return
        }

        // Video o link nuevo.
        if (m.kind == "video" || link != null) {
            io.log(if (link != null) "Link recibido" else "Video recibido")
            val ns = begin("video")
            ns.visual = File(ns.work, "video")
            try {
                fetchVideo(m, link, ns.visual)
                ns.visualHasSound = audible(ns.visual)
                ns.visualMs = StickerMaker.videoDurationMs(ns.visual)
            } catch (e: Exception) {
                io.log("Error: ${e.message}")
                end()
                io.reply(when {
                    e is StickerException -> e.message ?: "No pude descargar ese video de TikTok."
                    link != null -> "No pude descargar ese video de TikTok. Puede ser privado, estar borrado, o ser de fotos."
                    else -> "No pude abrir ese video. Probá mandándolo de nuevo."
                })
                return
            }
            askSound(ns); return
        }

        // Sticker nuevo.
        if (m.kind == "sticker") {
            io.log("Sticker recibido")
            val ns = begin("sticker")
            ns.visual = File(ns.work, "sticker.webp")
            try { io.download(m.id, ns.visual) } catch (e: Exception) {
                io.log("Error: ${e.message}"); end(); io.reply("No pude abrir ese sticker. Probá mandándolo de nuevo."); return
            }
            askSound(ns); return
        }

        // Atajo: un audio en cualquier momento es el sonido.
        if (cur != null && m.kind == "audio") {
            io.log("Audio recibido")
            val f = File(cur.work, "sonido-${System.nanoTime()}")
            try { io.download(m.id, f) } catch (e: Exception) {
                io.log("Error: ${e.message}"); io.reply("No pude abrir ese audio. Mandámelo de nuevo. $CANCEL_HINT"); return
            }
            useSound(cur, Sound(f, Audio.durationMs(f))); return
        }

        if (m.kind == "texto" && word(m.text) in HELLO) { io.reply(HELP); return }
        val ss = cur ?: return
        if (m.kind != "texto") return

        val n = optionNumber(m.text)
        fun pick(opts: List<Opt>) = if (n != null && n in 1..opts.size) opts[n - 1].id else null
        fun wrong(count: Int) = io.reply("Respondé con un número del 1 al $count. $CANCEL_HINT")

        when (ss.step) {
            "sonido" -> {
                val opts = soundOptions(ss)
                when (pick(opts)) {
                    null -> wrong(opts.size)
                    "propio" -> useSound(ss, Sound(null, Audio.durationMs(ss.visual), own = true))
                    "audio" -> { ss.step = "esperaAudio"; io.reply("Mandame el audio o la nota de voz. $CANCEL_HINT") }
                    else -> { ss.step = "esperaVideo"; io.reply("Mandame el video, o un link de TikTok, del que saco el sonido. $CANCEL_HINT") }
                }
            }
            "corto" -> when (pick(ss.options)) {
                null -> wrong(ss.options.size)
                "repetir" -> build(ss, repeat = true, length = repeatTarget(ss))
                else -> build(ss)
            }
            "largo" -> when (pick(ss.options)) {
                null -> wrong(ss.options.size)
                "primeros" -> build(ss, start = 0, length = ss.part, adjustable = true)
                "todo" -> build(ss, start = 0, length = MAX, adjustable = true)
                "desde" -> { ss.step = "desde"; io.reply("¿Desde qué segundo empiezo? Escribí el segundo, por ejemplo 12, o minuto y segundos, por ejemplo 1:05.\n$CANCEL_HINT") }
                else -> buildMany(ss)
            }
            "desde" -> {
                val v = parseSeconds(m.text) ?: return
                val snd = ss.sound!!
                if (v >= snd.ms - 500) { io.reply("El sonido dura ${fmt(snd.ms)}, así que no puedo empezar ahí. Escribí un número más chico."); return }
                ss.cutStart = v
                ss.step = "dura"
                val maxSec = max(1, (min(MAX, snd.ms - v) / 1000).toInt())
                io.reply("¿Cuántos segundos dura? Escribí un número del 1 al $maxSec.\n$CANCEL_HINT")
            }
            "dura" -> {
                val v = parseSeconds(m.text) ?: return
                if (v < 500 || v > MAX) { io.reply(TOO_LONG); return }
                build(ss, start = ss.cutStart, length = v, adjustable = true)
            }
            "ajustar" -> {
                val (a, b) = parseAdjust(m.text) ?: return
                val start = a ?: ss.cutStart
                val length = b ?: ss.cutLength
                val snd = ss.sound!!
                if (a != null && start >= snd.ms - 500) { io.reply("El sonido dura ${fmt(snd.ms)}, así que no puedo empezar ahí. Escribí un número más chico."); return }
                if (length < 500 || length > MAX) { io.reply(TOO_LONG); return }
                build(ss, start = start, length = length, adjustable = true)
            }
        }
    }

    private fun addExtra(ss: Session, m: Incoming, link: String?) {
        if (ss.extras.size >= MAX_EXTRAS) {
            io.reply("Ya junté ${ss.extras.size + 1} cosas en este proceso, que es el máximo. Seguí con la pregunta de antes, o escribí cancelar para empezar de nuevo."); return
        }
        val kind = when { m.kind == "sticker" -> "sticker"; m.kind == "audio" -> "audio"; else -> "video" }
        val f = File(ss.work, "extra-${ss.extras.size}-${System.nanoTime()}")
        try {
            if (kind == "video") fetchVideo(m, link, f) else io.download(m.id, f)
        } catch (e: Exception) {
            io.log("Error: ${e.message}")
            io.reply("No pude abrir eso que mandaste. Mandámelo de nuevo. $CANCEL_HINT"); return
        }
        ss.extras += kind to f
        snapshot(ss)
        val what = when (kind) { "sticker" -> "el sticker"; "audio" -> "el audio"; else -> "el video" }
        val n = ss.extras.size + 1
        io.reply("Sumé $what al proceso. Ya van $n cosas: para combinarlas, cambiar el orden o la duración, abrí «Editar el proceso actual» en la app. " +
            "Acá sigo con la primera: respondé la pregunta de antes.")
    }

    // ---------- Pasos ----------

    private fun soundOptions(ss: Session): List<Opt> = buildList {
        if (ss.kind == "video" && ss.visualHasSound) add(Opt("propio", "El sonido de este video"))
        add(Opt("audio", "Un audio o nota de voz"))
        add(Opt("otrovideo", if (ss.kind == "video") "El sonido de otro video" else "El sonido de un video"))
    }

    private fun askSound(ss: Session) {
        snapshot(ss)
        ss.step = "sonido"
        val what = when {
            ss.kind == "sticker" -> "tu sticker"
            ss.visualHasSound -> "tu video"
            else -> "tu video, pero no tiene sonido"
        }
        io.reply(menu("Recibí $what.", "¿Qué sonido le pongo?", soundOptions(ss)))
    }

    /** Lo que dura el sticker por defecto: el video principal (hasta 1 minuto), o el máximo si es un sticker. */
    private fun target(ss: Session) = if (ss.kind == "video" && ss.visualMs > 0) min(MAX, ss.visualMs) else MAX

    /** Hasta dónde se repite un sonido corto: lo que dura el video, o 5 segundos en un sticker. */
    private fun repeatTarget(ss: Session) = if (ss.kind == "video" && ss.visualMs > 0) target(ss) else STICKER_REPEAT

    private fun useSound(ss: Session, snd: Sound) {
        ss.sound = snd
        ss.cutStart = 0; ss.cutLength = MAX
        snapshot(ss)
        val name = when { snd.own -> "El sonido del video"; snd.fromVideo -> "El sonido de ese video"; else -> "El audio" }
        // Con su propio sonido, el sticker es el video entero (hasta 1 minuto).
        val goal = if (snd.own) MAX else target(ss)
        val onVideo = ss.kind == "video" && !snd.own
        ss.part = goal
        when {
            !snd.own && snd.ms in 1 until repeatTarget(ss) - MARGIN -> {
                ss.step = "corto"
                val until = if (onVideo) "Que se repita hasta completar el video (${fmt(goal)})" else "Que se repita hasta completar ${fmt(STICKER_REPEAT)}"
                ss.options = listOf(Opt("unavez", "Que suene una vez"), Opt("repetir", until))
                io.reply(menu("$name dura ${fmt(snd.ms)}${if (onVideo) " y el video ${fmt(goal)}" else ""}.", "¿Cómo lo uso?", ss.options))
            }
            snd.ms > goal + MARGIN -> {
                ss.step = "largo"
                ss.options = buildList {
                    add(Opt("primeros", if (onVideo) "Lo que dura el video: los primeros ${fmt(goal)}" else "${if (goal == MAX) "El primer minuto" else "Los primeros ${fmt(goal)}"}"))
                    if (onVideo && snd.ms <= MAX + MARGIN) add(Opt("todo", "Todo el audio (${fmt(snd.ms)}); el video se repite"))
                    add(Opt("desde", "Elijo desde qué segundo"))
                    if (snd.ms > MAX + MARGIN) {
                        val parts = countParts(snd.ms, goal)
                        add(Opt("varios", if (parts > MAX_MANY) "Varios stickers seguidos (salen $MAX_MANY, con los primeros ${fmt(MAX_MANY * goal)})"
                                          else "Varios stickers seguidos (salen $parts)"))
                    }
                }
                val intro = if (onVideo) "$name dura ${fmt(snd.ms)} y el video ${fmt(goal)}."
                            else "$name dura ${fmt(snd.ms)} y cada sticker dura como máximo ${fmt(MAX)}."
                io.reply(menu(intro, "¿Qué parte uso?", ss.options))
            }
            else -> build(ss, length = goal)
        }
    }

    private fun build(ss: Session, repeat: Boolean = false, start: Long = 0, length: Long = MAX, adjustable: Boolean = false) {
        try {
            val st = StickerMaker.make(ss.visual, ss.sound!!.file, ss.work, start, length, repeat)
            io.sendSticker(st)
            ss.made = true
            snapshot(ss, start, length, repeat)
            io.log("Sticker enviado (${st.seconds} s)")
        } catch (e: Exception) {
            io.log("Error: ${e.message}")
            val msg = if (e is StickerException) e.message else "Algo salió mal al hacer el sticker."
            io.reply("$msg Probá con otro número u otro sonido. $CANCEL_HINT")
            return
        }
        if (adjustable) {
            ss.step = "ajustar"
            ss.cutStart = start; ss.cutLength = length
            io.reply(if (ss.adjustTold) "¿Otro cambio? Escribí desde y un segundo, o dura y un número."
                else listOf("Ahí está tu sticker. Si querés cambiarlo, escribí:",
                    "desde y un segundo, para cambiar dónde empieza. Por ejemplo: desde 8",
                    "dura y un número, para cambiar cuánto dura. Por ejemplo: dura 3",
                    "Si ya está bien, no hace falta que hagas nada.").joinToString("\n"))
            ss.adjustTold = true
        } else end()
    }

    private fun buildMany(ss: Session) {
        val part = ss.part
        val total = min(MAX_MANY, countParts(ss.sound!!.ms, part))
        io.reply("Hago $total stickers. Te los mando en orden.")
        ss.made = true
        val skipped = ArrayList<Int>()
        for (i in 0 until total) {
            try { io.sendSticker(StickerMaker.make(ss.visual, ss.sound!!.file, ss.work, i * part, part)) }
            catch (e: Exception) { io.log("Error en la parte ${i + 1}: ${e.message}"); skipped.add(i + 1) }
        }
        val ok = total - skipped.size
        var msg = if (ok == total) "Listo, te mandé los $total stickers." else "Listo, te mandé $ok de $total stickers."
        if (skipped.isNotEmpty()) msg += " ${if (skipped.size == 1) "Salteé la parte" else "Salteé las partes"} ${skipped.joinToString(", ")}, porque no tenían sonido."
        io.reply(msg)
        end()
    }

    // ---------- Ayudas ----------

    private fun fetchVideo(m: Incoming, link: String?, dest: File) {
        if (link != null) { io.reply("Descargando el video de TikTok, esperá unos segundos."); io.downloadLink(link, dest) }
        else io.download(m.id, dest)
    }

    private fun audible(f: File): Boolean = try {
        Audio.hasAudio(f) && !Audio.isSilent(Audio.decode(f, 0, MAX))
    } catch (e: Exception) { false }
}
