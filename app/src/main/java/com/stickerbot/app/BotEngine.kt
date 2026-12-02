package com.stickerbot.app

import android.content.Context
import android.util.Log
import com.stickerbot.wacore.Bot
import com.stickerbot.wacore.Listener
import com.stickerbot.wacore.Wacore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Corazón de la app: la conexión con WhatsApp (núcleo en Go, que solo puede usar el chat propio),
 * la conversación del bot y el envío de stickers. Todo el trabajo pesado corre en un solo hilo,
 * un mensaje a la vez.
 */
object BotEngine {
    enum class State { SIN_VINCULAR, CONECTANDO, CONECTADO, DESCONECTADO }

    private const val TAG = "BotEngine"
    private lateinit var app: Context
    private var bot: Bot? = null
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var conversation: Conversation

    private val _state = MutableStateFlow(State.SIN_VINCULAR)
    val state: StateFlow<State> = _state
    /** Se pone en true cuando WhatsApp confirma la vinculación. */
    val justLinked = MutableStateFlow(false)
    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log

    @Synchronized
    fun init(ctx: Context) {
        if (bot != null) return
        app = ctx.applicationContext
        conversation = Conversation(convIO, File(app.cacheDir, "bot").apply { mkdirs() }, processDir(app))
        bot = Wacore.new_(File(app.filesDir, "whatsapp").path, listener)
        _state.value = if (bot!!.isLinked) State.DESCONECTADO else State.SIN_VINCULAR
    }

    private fun b(): Bot = bot ?: error("BotEngine sin iniciar")

    val isLinked get() = bot?.isLinked == true
    val ownNumber: String get() = bot?.ownNumber() ?: ""

    fun addLog(msg: String) {
        Log.i(TAG, msg)
        val line = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date()) + " " + msg
        _log.value = (_log.value + line).takeLast(50)
    }

    // ---------- Vinculación ----------

    /** Pide el código de 8 letras (bloquea: llamar fuera del hilo principal). */
    fun requestPairCode(phone: String): String {
        _state.value = State.CONECTANDO
        return b().pairCode(phone)
    }

    fun connect() {
        if (!isLinked) return
        if (b().isConnected) { _state.value = State.CONECTADO; return }
        _state.value = State.CONECTANDO
        worker.execute {
            try { b().connect() } catch (e: Exception) { addLog("No pude conectar: ${e.message}"); _state.value = State.DESCONECTADO }
        }
    }

    fun disconnect() {
        bot?.disconnect()
        if (isLinked) _state.value = State.DESCONECTADO
    }

    /** Desvincula la cuenta (bloquea). */
    fun logout() {
        try { b().logout() } catch (e: Exception) { addLog("Al desvincular: ${e.message}") }
        resetAfterLogout()
    }

    private fun resetAfterLogout() {
        bot?.disconnect()
        bot = null
        File(app.filesDir, "whatsapp").deleteRecursively()
        bot = Wacore.new_(File(app.filesDir, "whatsapp").path, listener)
        _state.value = State.SIN_VINCULAR
    }

    // ---------- Proceso actual (lo que el bot está haciendo en el chat) ----------

    fun processDir(ctx: Context) = File(ctx.filesDir, "proceso")
    fun currentProcess(ctx: Context): Proceso? = ProcessStore.load(processDir(ctx))

    /** El usuario terminó el proceso en el editor de la app: el bot deja de esperar respuesta en el chat. */
    fun finishProcessInApp() { worker.execute { conversation.finishedInApp() } }

    // ---------- Envío (también lo usa el editor) ----------

    /** Manda un sticker con sonido al chat propio (bloquea). */
    /**
     * description: la descripción del sticker. Va en dos lugares: la que leen TalkBack y los lectores de pantalla,
     * y el texto de la ventana que se abre al tocar el sticker (con author debajo). Vacías = ninguna.
     */
    fun sendSticker(s: SoundSticker, description: String = "", author: String = "") {
        if (description.isNotBlank() || author.isNotBlank()) {
            WebpTools.withInfo(s.webp.readBytes(), description.trim(), author.trim())?.let { s.webp.writeBytes(it) }
        }
        waitConnected()
        b().sendSoundSticker(s.webp.path, s.ogg.path, s.seconds, s.waveform, true, description.trim())
    }

    private fun waitConnected() {
        if (b().isConnected) return
        try { b().connect() } catch (_: Exception) {}
        val until = System.currentTimeMillis() + 20_000
        while (!b().isConnected && System.currentTimeMillis() < until) Thread.sleep(200)
        if (!b().isConnected) throw StickerException("No hay conexión con WhatsApp. Revisá internet y probá de nuevo.")
    }

    // ---------- Eventos de WhatsApp ----------

    private val listener = object : Listener {
        override fun onStatus(status: String) {
            when (status) {
                "conectado" -> { _state.value = State.CONECTADO; addLog("Conectado a WhatsApp") }
                "desconectado" -> if (isLinked) _state.value = State.DESCONECTADO
                "vinculado" -> { justLinked.value = true; addLog("Cuenta vinculada") }
                "sesion_cerrada" -> {
                    addLog("WhatsApp cerró la sesión. Hay que vincular de nuevo.")
                    worker.execute { resetAfterLogout() }
                }
            }
        }

        override fun onMessage(kind: String, id: String, text: String, mimetype: String, seconds: Long) {
            val m = Conversation.Incoming(kind, id, text)
            worker.execute {
                try {
                    if (conversation.wants(m)) conversation.handle(m)
                } catch (e: Exception) {
                    addLog("Error: ${e.message}")
                    try { b().sendText("Algo salió mal. Probá de nuevo.") } catch (_: Exception) {}
                }
            }
        }

        override fun onLog(level: String, msg: String) {
            if (level == "ERROR") Log.e(TAG, msg) else Log.w(TAG, msg)
        }
    }

    private val convIO = object : Conversation.IO {
        override fun reply(text: String) { b().sendText(text) }
        override fun sendSticker(s: SoundSticker) = this@BotEngine.sendSticker(s)
        override fun download(id: String, dest: File) { b().download(id, dest.path) }
        override fun downloadLink(url: String, dest: File) = TikTok.download(app, url, dest)
        override fun log(msg: String) = addLog(msg)
    }
}
