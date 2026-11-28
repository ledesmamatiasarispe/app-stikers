package com.stickerbot.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** Mantiene el bot conectado en segundo plano, con un aviso fijo (Android lo exige). */
class BotService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Bot activo", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Aviso fijo mientras el bot está escuchando tu chat"
        })
        startForeground(ID, notification("Conectando…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        BotEngine.init(this)
        // Busca actualizaciones (la revisión real se hace como mucho cada 12 horas).
        scope.launch(Dispatchers.IO) {
            while (true) {
                try { Updater.checkAndInstall(this@BotService) } catch (e: Exception) { BotEngine.addLog("Actualización: ${e.message}") }
                kotlinx.coroutines.delay(60 * 60 * 1000L)
            }
        }
        scope.launch {
            BotEngine.state.collectLatest { st ->
                val text = when (st) {
                    BotEngine.State.CONECTADO -> "Activo. Mandate un video o un sticker en tu chat contigo mismo."
                    BotEngine.State.CONECTANDO -> "Conectando…"
                    BotEngine.State.DESCONECTADO -> "Sin conexión. Reintentando…"
                    BotEngine.State.SIN_VINCULAR -> "Esperando que escribas el código de vinculación en WhatsApp…"
                }
                nm.notify(ID, notification(text))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        BotEngine.connect()
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        BotEngine.disconnect()
        super.onDestroy()
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Bot de Stickers")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setContentIntent(open)
            .build()
    }

    companion object {
        private const val CHANNEL = "bot"
        private const val ID = 1

        fun start(ctx: Context) {
            Prefs.botOn(ctx, true)
            ContextCompat.startForegroundService(ctx, Intent(ctx, BotService::class.java))
        }

        fun stop(ctx: Context) {
            Prefs.botOn(ctx, false)
            ctx.stopService(Intent(ctx, BotService::class.java))
        }
    }
}

/** Al prender el teléfono, vuelve a activar el bot si estaba activo. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (!Prefs.botOn(ctx)) return
        BotEngine.init(ctx)
        if (BotEngine.isLinked) ContextCompat.startForegroundService(ctx, Intent(ctx, BotService::class.java))
    }
}

object Prefs {
    private fun p(ctx: Context) = ctx.getSharedPreferences("bot", Context.MODE_PRIVATE)
    fun botOn(ctx: Context) = p(ctx).getBoolean("activo", false)
    fun botOn(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean("activo", on).apply()
}
