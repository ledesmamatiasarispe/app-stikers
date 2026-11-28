package com.stickerbot.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.IntentCompat
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Actualizaciones automáticas desde GitHub (Releases del repositorio público).
 * Cada versión se publica con la etiqueta "v<versionCode>" y el APK adjunto.
 * La primera actualización Android la hace confirmar; después la app se actualiza sola,
 * porque fue ella misma la que instaló la versión anterior.
 */
object Updater {
    private const val REPO = "ledesmamatiasarispe/app-stikers"
    private const val TAG = "Updater"
    private const val CHANNEL = "actualizaciones"
    private const val CHECK_EVERY_MS = 60 * 60 * 1000L // como mucho una consulta por hora

    class Release(val versionCode: Long, val name: String, val apkUrl: String)

    fun currentVersionCode(ctx: Context): Long = ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode
    fun currentVersionName(ctx: Context): String = ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""

    /** ¿Android deja que esta app instale actualizaciones? (permiso "instalar apps desconocidas") */
    fun canInstall(ctx: Context) = ctx.packageManager.canRequestPackageInstalls()

    /** Busca la última versión publicada (bloquea). null si no hay o no se pudo consultar. */
    fun latest(timeoutMs: Int = 15_000): Release? {
        val c = URL("https://api.github.com/repos/$REPO/releases/latest").openConnection() as HttpURLConnection
        c.useCaches = false
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("User-Agent", "BotDeStickers")
        c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs
        try {
            if (c.responseCode != 200) return null
            val j = JSONObject(c.inputStream.bufferedReader().readText())
            val code = j.getString("tag_name").removePrefix("v").toLongOrNull() ?: return null
            val assets = j.getJSONArray("assets")
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.getString("name").endsWith(".apk")) {
                    return Release(code, j.optString("name", "v$code"), a.getString("browser_download_url"))
                }
            }
            return null
        } finally { c.disconnect() }
    }

    /**
     * Revisión rápida antes de una acción: si pasó más de una hora desde la última, pregunta a GitHub
     * (pocos segundos como máximo). Devuelve la versión nueva si hay una que se pueda instalar, o null.
     * Sin internet o con error, devuelve null y la acción sigue normalmente.
     */
    fun quickCheck(ctx: Context): Release? {
        val prefs = ctx.getSharedPreferences("bot", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong("ultimaRevision", 0) < CHECK_EVERY_MS) return null
        prefs.edit().putLong("ultimaRevision", now).apply()
        val r = try { latest(timeoutMs = 4_000) } catch (e: Exception) { null } ?: return null
        return r.takeIf { it.versionCode > currentVersionCode(ctx) && canInstall(ctx) }
    }

    /** Descarga e instala una versión (bloquea). */
    fun installRelease(ctx: Context, r: Release) {
        BotEngine.addLog("Descargando la versión ${r.name}")
        val apk = File(ctx.cacheDir, "actualizacion.apk")
        download(r.apkUrl, apk)
        install(ctx, apk)
    }

    /**
     * Revisa y, si hay versión nueva, la descarga e instala (bloquea; llamar fuera del hilo principal).
     * force: revisar aunque se haya revisado hace poco. Devuelve un texto para mostrar o null si no pasó nada.
     */
    fun checkAndInstall(ctx: Context, force: Boolean = false): String? {
        val prefs = ctx.getSharedPreferences("bot", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!force && now - prefs.getLong("ultimaRevision", 0) < CHECK_EVERY_MS) return null
        prefs.edit().putLong("ultimaRevision", now).apply()
        val r = try { latest() } catch (e: Exception) { Log.w(TAG, "revisando: ${e.message}"); return if (force) "No pude revisar si hay actualizaciones. Revisá la conexión a internet." else null }
            ?: return if (force) "No pude revisar si hay actualizaciones." else null
        if (r.versionCode <= currentVersionCode(ctx)) return if (force) "Ya tenés la última versión." else null
        if (!canInstall(ctx)) {
            notify(ctx, "Hay una versión nueva", "Abrí Bot de Stickers y tocá «Permitir actualizaciones automáticas».", null)
            return "Hay una versión nueva, pero falta el permiso para instalarla. Tocá «Permitir actualizaciones automáticas»."
        }
        installRelease(ctx, r)
        return "Instalando la versión ${r.name}…"
    }

    private fun download(url: String, dest: File) {
        var u = URL(url)
        repeat(5) {
            val c = u.openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", "BotDeStickers")
            c.connectTimeout = 20_000; c.readTimeout = 60_000
            try {
                when (c.responseCode) {
                    in 300..399 -> { u = URL(u, c.getHeaderField("Location")); return@repeat }
                    200 -> { c.inputStream.use { i -> dest.outputStream().use { i.copyTo(it) } }; return }
                    else -> throw IllegalStateException("descarga: HTTP ${c.responseCode}")
                }
            } finally { c.disconnect() }
        }
        throw IllegalStateException("descarga: demasiadas redirecciones")
    }

    private fun install(ctx: Context, apk: File) {
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(ctx.packageName)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            s.openWrite("app.apk", 0, apk.length()).use { out -> apk.inputStream().use { it.copyTo(out) }; s.fsync(out) }
            val intent = Intent(ctx, InstallResultReceiver::class.java)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            s.commit(PendingIntent.getBroadcast(ctx, id, intent, flags).intentSender)
        }
    }

    fun notify(ctx: Context, title: String, text: String, intent: Intent?) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Actualizaciones", NotificationManager.IMPORTANCE_DEFAULT))
        val target = intent ?: Intent(ctx, MainActivity::class.java)
        val pending = PendingIntent.getActivity(ctx, 2, target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        nm.notify(2, NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title).setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(pending).setAutoCancel(true).build())
    }
}

/** Resultado de la instalación. Si Android pide confirmación, se avisa con una notificación. */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java) ?: return
                Updater.notify(ctx, "Actualización lista", "Tocá para instalar la versión nueva de Bot de Stickers.", confirm)
                try { ctx.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
            }
            PackageInstaller.STATUS_SUCCESS -> Log.i("Updater", "actualizada")
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "error"
                BotEngine.addLog("No se pudo actualizar: $msg")
            }
        }
    }
}
