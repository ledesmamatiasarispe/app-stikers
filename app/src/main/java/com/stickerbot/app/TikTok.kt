package com.stickerbot.app

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.CookieManager
import java.net.HttpURLConnection
import java.net.URL

/**
 * Descarga de videos de TikTok, igual que lo hace yt-dlp: se abre la página del video, se leen los datos
 * que TikTok trae adentro (__UNIVERSAL_DATA_FOR_REHYDRATION__) y se descarga la dirección del video con
 * las mismas cookies de esa visita. Si TikTok cambia su página, esto puede dejar de andar y hay que ajustarlo.
 */
object TikTok {
    private const val UA = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36"
    private const val MAX_BYTES = 80L * 1024 * 1024

    fun download(ctx: Context, url: String, dest: File) {
        val cookies = CookieManager()
        val page = fetch(url, cookies, referer = null)
        val html = page.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        page.disconnect()

        val json = Regex("""<script id="__UNIVERSAL_DATA_FOR_REHYDRATION__"[^>]*>(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)
            .find(html)?.groupValues?.get(1)
            ?: throw StickerException("No pude leer ese link de TikTok.")
        val detail = JSONObject(json).getJSONObject("__DEFAULT_SCOPE__").optJSONObject("webapp.video-detail")
            ?: throw StickerException("No encontré un video en ese link de TikTok.")
        if (detail.optInt("statusCode", 0) != 0) throw StickerException("Ese video de TikTok es privado o fue borrado.")
        val item = detail.getJSONObject("itemInfo").getJSONObject("itemStruct")
        if (item.has("imagePost")) throw StickerException("Ese TikTok es de fotos, no de video.")
        val video = item.getJSONObject("video")
        val addr = listOf(video.optString("playAddr"), video.optString("downloadAddr"))
            .firstOrNull { it.startsWith("http") }
            ?: video.optJSONArray("bitrateInfo")?.optJSONObject(0)?.optJSONObject("PlayAddr")
                ?.optJSONArray("UrlList")?.optString(0)?.takeIf { it.startsWith("http") }
            ?: throw StickerException("No encontré el video en ese link de TikTok.")

        val c = fetch(addr, cookies, referer = "https://www.tiktok.com/")
        try {
            if (c.contentLengthLong > MAX_BYTES) throw StickerException("Ese video de TikTok es demasiado pesado.")
            c.inputStream.use { i ->
                dest.outputStream().use { o ->
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = i.read(buf); if (n < 0) break
                        total += n
                        if (total > MAX_BYTES) throw StickerException("Ese video de TikTok es demasiado pesado.")
                        o.write(buf, 0, n)
                    }
                }
            }
        } finally { c.disconnect() }
        if (dest.length() < 10_000) throw StickerException("No pude descargar ese video de TikTok.")
    }

    /** GET siguiendo redirecciones a mano y guardando las cookies de cada respuesta. */
    private fun fetch(start: String, cookies: CookieManager, referer: String?): HttpURLConnection {
        var url = URL(start)
        repeat(8) {
            val c = url.openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 20_000; c.readTimeout = 60_000
            c.setRequestProperty("User-Agent", UA)
            c.setRequestProperty("Accept-Language", "es-AR,es;q=0.9,en;q=0.8")
            referer?.let { c.setRequestProperty("Referer", it) }
            cookies.get(url.toURI(), emptyMap())["Cookie"]?.takeIf { it.isNotEmpty() }?.let {
                c.setRequestProperty("Cookie", it.joinToString("; "))
            }
            val code = c.responseCode
            cookies.put(url.toURI(), c.headerFields.filterKeys { it != null })
            if (code in 300..399) {
                url = URL(url, c.getHeaderField("Location") ?: throw StickerException("No pude abrir ese link de TikTok."))
                c.disconnect()
                return@repeat
            }
            if (code != 200 && code != 206) { c.disconnect(); throw StickerException("TikTok no dejó abrir ese link (error $code).") }
            return c
        }
        throw StickerException("No pude abrir ese link de TikTok.")
    }

}
