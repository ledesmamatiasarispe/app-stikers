package com.stickerbot.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.google.android.material.R as M

class MainActivity : AppCompatActivity() {
    private lateinit var page: LinearLayout
    private var shownLinked: Boolean? = null

    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { startBot() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        BotEngine.init(this)
        page = scrollPage()
        supportActionBar?.setDisplayShowTitleEnabled(false) // el título ya está como encabezado en la página
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(BotEngine.state, BotEngine.justLinked) { st, j -> st to j }.collect { (st, linkedNow) ->
                    val linked = st != BotEngine.State.SIN_VINCULAR && BotEngine.isLinked
                    if (linkedNow) {
                        BotEngine.justLinked.value = false
                        showHome(announce = "Listo, tu WhatsApp quedó vinculado.")
                        Prefs.botOn(this@MainActivity, true)
                        startBotAsking()
                    } else if (linked != shownLinked) {
                        if (linked) showHome() else showSetup()
                    } else {
                        statusView?.text = statusText(st)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (shownLinked == true) refreshButtons()
        lifecycleScope.launch(Dispatchers.IO) { try { Updater.checkAndInstall(this@MainActivity) } catch (_: Exception) {} }
    }

    // ---------- Primera vez: vincular ----------

    private fun showSetup() {
        shownLinked = false
        statusView = null
        page.removeAllViews()
        page.title("Bot de Stickers")
        page.body("Esta app hace stickers con sonido para WhatsApp. Se conecta a tu WhatsApp como un dispositivo vinculado, igual que WhatsApp Web.")
        page.tip("🔒", "Solo usa tu chat contigo mismo. No puede leer ni escribir en ningún otro chat.")
        page.tip("⚠️", "WhatsApp no aprueba las apps que no son oficiales. Usala con moderación: unos stickers de vez en cuando.")
        page.subtitle("Paso 1: tu número")
        val phone = page.textField("Tu número de WhatsApp", "Con código de país y sin el 0 ni el 15. Ejemplo de Argentina: 54 9 11 1234 5678").apply {
            inputType = InputType.TYPE_CLASS_PHONE
        }
        val status = page.live()
        val codeBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        page.primary("Pedir código de vinculación") {
            val digits = normalizePhone(phone.text.toString())
            if (digits.length < 8) { status.text = "Escribí tu número completo, con código de país."; return@primary }
            status.text = "Pidiendo el código…"
            // El servicio en primer plano evita que el teléfono congele la app mientras estás en
            // WhatsApp escribiendo el código (si se congela, la vinculación no termina).
            BotService.start(this)
            lifecycleScope.launch {
                try {
                    val code = withContext(Dispatchers.IO) { BotEngine.requestPairCode(digits) }
                    status.text = ""
                    showCode(codeBox, code)
                } catch (e: Exception) {
                    status.text = "No pude pedir el código: ${e.message}. Revisá el número y la conexión a internet."
                }
            }
        }
        page.addView(codeBox)
    }

    private fun showCode(box: LinearLayout, code: String) {
        box.removeAllViews()
        box.subtitle("Paso 2: escribí este código en WhatsApp")
        val pretty = if (code.length == 8) "${code.take(4)}-${code.drop(4)}" else code
        val spelled = pretty.map { if (it == '-') "guion" else it.toString() }.joinToString(", ")
        box.addView(TextView(this).apply {
            text = pretty
            textSize = 44f
            gravity = Gravity.CENTER
            letterSpacing = 0.15f
            setTextIsSelectable(true)
            contentDescription = "Código: $spelled"
            setPadding(0, dp(12), 0, dp(12))
        })
        box.body("1. WhatsApp te va a mostrar una notificación para vincular un dispositivo. Tocala y escribí el código.")
        box.body("2. Si no aparece: abrí WhatsApp, entrá a Ajustes, Dispositivos vinculados, Vincular dispositivo, y tocá «Vincular con número de teléfono».")
        box.body("El guion no se escribe. El código vence en unos minutos.", muted = true)
        box.secondary("Copiar el código") {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("código", code))
            box.announceForAccessibility("Código copiado")
        }
        box.secondary("Abrir WhatsApp") {
            packageManager.getLaunchIntentForPackage("com.whatsapp")?.let { startActivity(it) }
                ?: box.announceForAccessibility("No encontré WhatsApp en este teléfono")
        }
        box.live("Esperando que escribas el código en WhatsApp…")
        box.announceForAccessibility("Tu código es $spelled")
    }

    /** Solo dígitos; a los celulares argentinos sin el 9 se lo agrega (WhatsApp lo necesita). */
    private fun normalizePhone(raw: String): String {
        var d = raw.replace(Regex("\\D"), "").trimStart('0')
        if (d.startsWith("54") && !d.startsWith("549") && d.length == 12) d = "549" + d.drop(2)
        return d
    }

    // ---------- Ya vinculado ----------

    private var statusView: TextView? = null
    private var toggle: MaterialButton? = null
    private var batteryButton: MaterialButton? = null
    private var updateButton: MaterialButton? = null

    private fun statusText(st: BotEngine.State) = "Estado: " + when (st) {
        BotEngine.State.CONECTADO -> "conectado a WhatsApp."
        BotEngine.State.CONECTANDO -> "conectando…"
        BotEngine.State.DESCONECTADO -> if (Prefs.botOn(this)) "sin conexión, reintentando." else "bot apagado."
        BotEngine.State.SIN_VINCULAR -> "falta vincular."
    }

    private fun showHome(announce: String? = null) {
        shownLinked = true
        page.removeAllViews()
        page.title("Bot de Stickers")
        page.body("Vinculado al número +${BotEngine.ownNumber}.", muted = true)
        statusView = page.live(statusText(BotEngine.state.value))
        toggle = page.primary("") { if (Prefs.botOn(this)) { BotService.stop(this); refreshButtons() } else startBotAsking() }
        page.secondary("Crear un sticker con el editor") { startActivity(Intent(this, EditorActivity::class.java)) }

        page.subtitle("Cómo usar el bot")
        page.body("En WhatsApp, abrí el chat contigo mismo (el que tiene tu nombre y dice «Tú»).")
        page.body("Mandá un video, un link de TikTok o un sticker. El bot te pregunta qué sonido ponerle con opciones numeradas, y vos respondés con el número.")
        page.body("Escribí «hola» en ese chat para ver la ayuda, o «cancelar» para empezar de nuevo.")

        page.subtitle("Ajustes")
        batteryButton = page.secondary("Permitir que funcione siempre") {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        }
        page.body("Sin este permiso, el teléfono puede cortar el bot cuando no lo usás.", muted = true).also { it.tag = "batteryHint" }
        updateButton = page.secondary("Permitir actualizaciones automáticas") {
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
        }
        page.body("La app se actualiza sola desde internet. Para eso, Android pide que le des permiso para instalar apps.", muted = true).also { it.tag = "updateHint" }
        val updateStatus = page.live()
        page.secondary("Buscar actualizaciones ahora") {
            updateStatus.text = "Buscando…"
            lifecycleScope.launch {
                updateStatus.text = withContext(Dispatchers.IO) {
                    try { Updater.checkAndInstall(this@MainActivity, force = true) } catch (e: Exception) { "No pude actualizar: ${e.message}" }
                } ?: ""
            }
        }
        page.body("Versión ${Updater.currentVersionName(this)}.", muted = true)
        page.secondary("Desvincular mi WhatsApp") {
            confirm("¿Desvincular tu WhatsApp de esta app?", "Desvincular") {
                BotService.stop(this)
                lifecycleScope.launch { withContext(Dispatchers.IO) { BotEngine.logout() } }
            }
        }
        refreshButtons()
        if (Prefs.botOn(this)) startBot()
        announce?.let { page.announceForAccessibility(it) }
    }

    private fun refreshButtons() {
        val on = Prefs.botOn(this)
        toggle?.text = if (on) "Apagar el bot" else "Activar el bot"
        toggle?.contentDescription = if (on) "Apagar el bot. Ahora está activo." else "Activar el bot. Ahora está apagado."
        val ignoring = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        batteryButton?.visibility = if (ignoring) View.GONE else View.VISIBLE
        page.findViewWithTag<View>("batteryHint")?.visibility = if (ignoring) View.GONE else View.VISIBLE
        statusView?.text = statusText(BotEngine.state.value)
        val canUpdate = Updater.canInstall(this)
        updateButton?.visibility = if (canUpdate) View.GONE else View.VISIBLE
        page.findViewWithTag<View>("updateHint")?.visibility = if (canUpdate) View.GONE else View.VISIBLE
    }

    private fun startBotAsking() {
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else startBot()
    }

    private fun startBot() {
        BotService.start(this)
        refreshButtons()
    }
}
