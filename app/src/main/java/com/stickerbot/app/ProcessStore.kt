package com.stickerbot.app

import org.json.JSONObject
import java.io.File
import java.nio.file.Files

/**
 * «Proceso actual»: lo que el usuario está haciendo con el bot en el chat (video o sticker, sonido elegido
 * y recorte). El bot lo guarda en cada paso para que la app lo pueda abrir en el editor.
 * Se guarda en disco, así sobrevive aunque el teléfono reinicie la app.
 */
class Proceso(
    val kind: String,            // "video" o "sticker"
    val visual: File,
    val visualHasSound: Boolean,
    val ownSound: Boolean,       // el sonido es el del propio video
    val sound: File?,            // sonido aparte (audio u otro video), si hay
    val soundMs: Long,
    val start: Long,             // dónde empieza el sonido (o el video, si es su propio sonido)
    val length: Long,
    val repeat: Boolean,
    val summary: String,
    val active: Boolean,         // true: el bot todavía está esperando una respuesta
    val updatedAt: Long,
    /** Lo demás que el usuario mandó en el mismo proceso, en orden: ("video" | "sticker" | "audio", archivo). */
    val extras: List<Pair<String, File>> = emptyList(),
)

object ProcessStore {
    private const val META = "proceso.json"
    private const val MAX_AGE_MS = 24 * 60 * 60 * 1000L

    /** Pone una copia del archivo en la carpeta del proceso (enlace instantáneo si se puede). */
    private fun place(src: File, dir: File, name: String): File {
        val dest = File(dir, name)
        if (dest.exists() && dest.length() == src.length() && dest.lastModified() >= src.lastModified()) return dest
        dest.delete()
        try { Files.createLink(dest.toPath(), src.toPath()) } catch (e: Exception) { src.copyTo(dest, overwrite = true) }
        return dest
    }

    @Synchronized
    fun save(dir: File, kind: String, visual: File, visualHasSound: Boolean, ownSound: Boolean, sound: File?,
             soundMs: Long, start: Long, length: Long, repeat: Boolean, summary: String, active: Boolean,
             extras: List<Pair<String, File>> = emptyList()) {
        dir.mkdirs()
        val v = place(visual, dir, if (kind == "sticker") "visual.webp" else "visual.mp4")
        val s = sound?.let { place(it, dir, "sonido") }
        if (s == null) File(dir, "sonido").delete()
        val ex = org.json.JSONArray()
        extras.forEachIndexed { i, (kind, f) -> ex.put(JSONObject().put("kind", kind).put("file", place(f, dir, "extra-$i").name)) }
        dir.listFiles()?.filter { it.name.startsWith("extra-") && (it.name.removePrefix("extra-").toIntOrNull() ?: 0) >= extras.size }?.forEach { it.delete() }
        val j = JSONObject()
            .put("kind", kind).put("visual", v.name).put("visualHasSound", visualHasSound)
            .put("ownSound", ownSound).put("sound", s?.name ?: "").put("soundMs", soundMs)
            .put("start", start).put("length", length).put("repeat", repeat)
            .put("summary", summary).put("active", active).put("updatedAt", System.currentTimeMillis())
            .put("extras", ex)
        File(dir, META).writeText(j.toString())
    }

    @Synchronized
    fun setActive(dir: File, active: Boolean) {
        val f = File(dir, META)
        if (!f.exists()) return
        f.writeText(JSONObject(f.readText()).put("active", active).toString())
    }

    @Synchronized
    fun clear(dir: File) { dir.deleteRecursively() }

    /** El proceso guardado, si existe y tiene menos de un día. */
    @Synchronized
    fun load(dir: File): Proceso? {
        val f = File(dir, META)
        if (!f.exists()) return null
        return try {
            val j = JSONObject(f.readText())
            if (System.currentTimeMillis() - j.getLong("updatedAt") > MAX_AGE_MS) return null
            val visual = File(dir, j.getString("visual")).takeIf { it.exists() } ?: return null
            Proceso(
                kind = j.getString("kind"), visual = visual, visualHasSound = j.optBoolean("visualHasSound"),
                ownSound = j.optBoolean("ownSound"),
                sound = j.optString("sound").takeIf { it.isNotEmpty() }?.let { File(dir, it) }?.takeIf { it.exists() },
                soundMs = j.optLong("soundMs"), start = j.optLong("start"), length = j.optLong("length", StickerMaker.MAX_MS),
                repeat = j.optBoolean("repeat"), summary = j.optString("summary"), active = j.optBoolean("active"),
                updatedAt = j.getLong("updatedAt"),
                extras = j.optJSONArray("extras")?.let { a ->
                    (0 until a.length()).mapNotNull { i ->
                        val o = a.getJSONObject(i)
                        File(dir, o.getString("file")).takeIf { it.exists() }?.let { o.getString("kind") to it }
                    }
                } ?: emptyList(),
            )
        } catch (e: Exception) { null }
    }
}
