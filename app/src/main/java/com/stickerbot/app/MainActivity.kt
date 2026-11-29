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
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Pantalla principal: un menú de inicio siempre igual, con tarjetas grandes.
 * Cada opción abre su pantalla; el botón atrás vuelve al menú.
 */
/** Página de donaciones (Cafecito). Vacía = la tarjeta no se muestra. */
const val DONATION_URL = ""

class MainActivity : AppCompatActivity() {
    private enum class Screen { MENU, VINCULAR, AYUDA, AJUSTES }

    private lateinit var page: LinearLayout
    private var screen = Screen.MENU
    private var statusView: TextView? = null

    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { startBot() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        BotEngine.init(this)
        page = scrollPage()
        supportActionBar?.setDisplayShowTitleEnabled(false)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (screen != Screen.MENU) show(Screen.MENU) else { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
            }
        })
        show(Screen.MENU)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    BotEngine.justLinked.collect { linked ->
                        if (!linked) return@collect
                        BotEngine.justLinked.value = false
                        Prefs.botOn(this@MainActivity, true)
                        show(Screen.MENU, announce = "Listo, tu WhatsApp quedó vinculado. El bot está activo.")
                        startBotAsking()
                    }
                }
                BotEngine.state.collect { st ->
                    if (screen == Screen.MENU) paintStatus(st) else statusView?.text = statusText(st)
                    // Si se desvinculó, el menú cambia (vuelve a ofrecer «Vincular»).
                    if (screen == Screen.MENU && st == BotEngine.State.SIN_VINCULAR && menuShowsLinked == true) show(Screen.MENU)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (screen == Screen.MENU || screen == Screen.AJUSTES) show(screen)
    }

    private fun show(s: Screen, announce: String? = null) {
        screen = s
        statusView = null
        page.removeAllViews()
        supportActionBar?.setDisplayHomeAsUpEnabled(s != Screen.MENU)
        when (s) {
            Screen.MENU -> menu()
            Screen.VINCULAR -> setup()
            Screen.AYUDA -> help()
            Screen.AJUSTES -> settings()
        }
        announce?.let { page.announceForAccessibility(it) }
    }

    override fun onSupportNavigateUp(): Boolean { show(Screen.MENU); return true }

    // ---------- Menú de inicio ----------

    private var menuShowsLinked: Boolean? = null

    private fun menu() {
        val linked = BotEngine.isLinked
        menuShowsLinked = linked
        page.colorHeader("🔊", "Bot de Stickers", "Stickers con sonido para WhatsApp", Palette.CABECERA_1, Palette.CABECERA_2)
        statusView = page.statusPill()
        paintStatus(BotEngine.state.value)

        if (!linked) {
            page.colorCard("🔗", "Vincular mi WhatsApp", "Lo primero: conectá la app a tu WhatsApp con un código.", Palette.VERDE) { beforeAction { show(Screen.VINCULAR) } }
        } else {
            val on = Prefs.botOn(this)
            page.colorCard("🤖", if (on) "Apagar el bot" else "Activar el bot",
                if (on) "Ahora está activo y responde en tu chat contigo mismo." else "Ahora está apagado.",
                if (on) Palette.VERDE else Palette.ROJO) {
                beforeAction {
                    if (Prefs.botOn(this)) BotService.stop(this) else startBotAsking()
                    show(Screen.MENU, announce = if (Prefs.botOn(this)) "Bot activado" else "Bot apagado")
                }
            }
        }
        // Lo que el bot está haciendo en el chat (o lo último que hizo), para seguirlo en el editor.
        BotEngine.currentProcess(this)?.let { p ->
            page.colorCard("✏️", if (p.active) "Editar el proceso actual" else "Editar el último sticker",
                p.summary + if (p.active) " El bot está esperando tu respuesta en el chat." else "", Palette.TURQUESA) {
                beforeAction {
                    // Con varias cosas juntas, se abre el editor de pistas (el simple maneja una sola imagen y un sonido).
                    val target = if (p.extras.isNotEmpty()) TracksActivity::class.java else EditorActivity::class.java
                    startActivity(Intent(this, target).putExtra(EditorActivity.EXTRA_PROCESO, true))
                }
            }
        }
        page.colorCard("🎬", "Editor de stickers", "Elegí un video, GIF o foto, ponele sonido y mandalo como sticker.", Palette.VIOLETA) {
            beforeAction { startActivity(Intent(this, EditorActivity::class.java)) }
        }
        page.colorCard("🎚️", "Editor de pistas", "Video, GIF o foto con varios sonidos juntos: movés cada sonido al momento justo.", Palette.ROSA) {
            beforeAction { startActivity(Intent(this, TracksActivity::class.java)) }
        }
        page.colorCard("❓", "Cómo se usa", "Qué mandar en tu chat y cómo responder al bot.", Palette.AZUL) { beforeAction { show(Screen.AYUDA) } }
        page.colorCard("🔄", "Buscar actualizaciones", "Versión instalada: ${Updater.currentVersionName(this)}.", Palette.NARANJA) { checkUpdates() }
        updateStatus = page.live()
        page.colorCard("⚙️", "Ajustes", "Batería, permisos y desvincular.", Palette.GRIS) { beforeAction { show(Screen.AJUSTES) } }
        if (DONATION_URL.isNotEmpty()) {
            page.colorCard("☕", "Apoyar el proyecto", "Si te sirve la app, podés invitarme un cafecito. Es opcional.", Palette.ROSA) {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(DONATION_URL)))
            }
        }
    }

    /** Estado con color: verde conectado, ámbar conectando, rojo sin conexión o sin vincular. */
    private fun paintStatus(st: BotEngine.State) {
        val color = when (st) {
            BotEngine.State.CONECTADO -> Palette.VERDE
            BotEngine.State.CONECTANDO -> Palette.AMBAR
            BotEngine.State.DESCONECTADO -> if (Prefs.botOn(this)) Palette.ROJO else Palette.GRIS
            BotEngine.State.SIN_VINCULAR -> Palette.ROJO
        }
        statusView?.setPill(statusText(st), color)
    }

    private var updateStatus: TextView? = null

    /**
     * Antes de cada acción del menú: si pasó más de una hora, revisa rápido si hay versión nueva.
     * Si hay, actualiza en vez de hacer la acción; si no (o no hay internet), hace la acción.
     */
    private fun beforeAction(action: () -> Unit) {
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) { Updater.quickCheck(this@MainActivity) }
            if (r == null) { action(); return@launch }
            val msg = "Hay una versión nueva, la ${r.name}. Actualizando, la app se va a reiniciar."
            updateStatus?.text = msg
            page.announceForAccessibility(msg)
            try { withContext(Dispatchers.IO) { Updater.installRelease(this@MainActivity, r) } }
            catch (e: Exception) { updateStatus?.text = "No pude actualizar: ${e.message}"; action() }
        }
    }

    private fun checkUpdates() {
        val st = updateStatus
        st?.text = "Buscando actualizaciones…"
        lifecycleScope.launch {
            val msg = withContext(Dispatchers.IO) {
                try { Updater.checkAndInstall(this@MainActivity, force = true) } catch (e: Exception) { "No pude actualizar: ${e.message}" }
            } ?: ""
            st?.text = msg
            if (msg.contains("falta el permiso")) {
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            }
        }
    }

    private fun statusText(st: BotEngine.State) = "Estado: " + when (st) {
        BotEngine.State.CONECTADO -> "conectado a WhatsApp."
        BotEngine.State.CONECTANDO -> "conectando…"
        BotEngine.State.DESCONECTADO -> if (Prefs.botOn(this)) "sin conexión, reintentando." else "bot apagado."
        BotEngine.State.SIN_VINCULAR -> "falta vincular tu WhatsApp."
    }

    // ---------- Vincular ----------

    private fun setup() {
        page.title("Vincular mi WhatsApp")
        page.body("La app se conecta a tu WhatsApp como un dispositivo vinculado, igual que WhatsApp Web.")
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

    // ---------- Ayuda ----------

    private fun help() {
        page.title("Cómo se usa")
        page.subtitle("El bot")
        page.body("1. En WhatsApp, abrí el chat contigo mismo: el que tiene tu nombre y dice «Tú».")
        page.body("2. Mandá un video, un link de TikTok o un sticker.")
        page.body("3. El bot te pregunta qué sonido ponerle, con opciones numeradas. Respondé con el número.")
        page.body("4. Te llega el sticker con sonido. Guardalo en favoritos o reenvialo.")
        page.body("Escribí «hola» en ese chat para ver la ayuda, o «cancelar» para empezar de nuevo.", muted = true)
        page.subtitle("El editor")
        page.body("Elegí un video, marcá la parte con la barra de dos topes o con los botones menos y más, elegí el sonido y tocá «Mandar a mi chat de WhatsApp».")
        page.body("También podés compartir un video desde la galería u otra app y elegir «Hacer sticker con sonido».", muted = true)
    }

    // ---------- Ajustes ----------

    private fun settings() {
        page.title("Ajustes")
        if (BotEngine.isLinked) page.body("Vinculado al número +${BotEngine.ownNumber}.", muted = true)

        val ignoring = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        page.subtitle("Batería")
        if (ignoring) page.body("Listo: el teléfono no corta el bot para ahorrar batería.")
        else {
            page.body("Sin este permiso, el teléfono puede cortar el bot cuando no lo usás.")
            page.secondary("Permitir que funcione siempre") {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            }
        }

        page.subtitle("Actualizaciones")
        if (Updater.canInstall(this)) page.body("Listo: la app se actualiza sola.")
        else {
            page.body("Para actualizarse sola, Android pide que le des permiso para instalar apps.")
            page.secondary("Permitir actualizaciones automáticas") {
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            }
        }

        if (BotEngine.isLinked) {
            page.subtitle("Cuenta")
            page.secondary("Desvincular mi WhatsApp") {
                confirm("¿Desvincular tu WhatsApp de esta app?", "Desvincular") {
                    BotService.stop(this)
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) { BotEngine.logout() }
                        show(Screen.MENU, announce = "Tu WhatsApp quedó desvinculado.")
                    }
                }
            }
        }
    }

    // ---------- Bot ----------

    private fun startBotAsking() {
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else startBot()
    }

    private fun startBot() {
        BotService.start(this)
        if (screen == Screen.MENU) show(Screen.MENU)
    }
}
