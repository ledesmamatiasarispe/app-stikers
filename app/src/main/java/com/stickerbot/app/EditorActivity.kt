package com.stickerbot.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.slider.RangeSlider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.min

/**
 * Editor: elegís un video, marcás la parte (máximo 5 segundos) con la barra de dos topes
 * o con los botones − y +, elegís el sonido y lo mandás a tu chat de WhatsApp.
 */
class EditorActivity : AppCompatActivity() {
    private val work by lazy { File(cacheDir, "editor").apply { mkdirs() } }
    private var video: File? = null
    private var videoMs = 0L
    private var otherSound: File? = null
    private var useOtherSound = false

    private var startMs = 0L
    private var lengthMs = StickerMaker.MAX_MS

    private lateinit var page: LinearLayout
    private lateinit var editorBox: LinearLayout
    private lateinit var status: TextView
    private var player: ExoPlayer? = null
    private var slider: RangeSlider? = null
    private var rangeText: TextView? = null
    private var startStepper: Stepper? = null
    private var lengthStepper: Stepper? = null
    private var playButton: MaterialButton? = null
    private val handler = Handler(Looper.getMainLooper())
    private var updating = false

    private val pickVideo = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> uri?.let { loadVideo(it) } }
    private val pickSound = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { loadSound(it) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        BotEngine.init(this)
        page = scrollPage(back = true)
        supportActionBar?.setDisplayShowTitleEnabled(false)
        page.title("Editor de stickers")
        page.body("Elegí un video, marcá la parte que querés (hasta 5 segundos) y mandala a tu chat de WhatsApp como sticker con sonido.")
        page.primary("Elegir un video") {
            pickVideo.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
        }
        status = page.live()
        editorBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        page.addView(editorBox)

        // También se puede llegar compartiendo un video desde otra app (galería, TikTok, WhatsApp…).
        if (intent?.action == Intent.ACTION_SEND) {
            val stream = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            val link = intent.getStringExtra(Intent.EXTRA_TEXT)?.let { Conversation.tiktokLink(it) }
            when {
                stream != null -> loadVideo(stream)
                link != null -> loadTikTok(link)
                else -> status.text = "Eso que compartiste no es un video ni un link de TikTok."
            }
        }
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    override fun onStop() {
        super.onStop()
        player?.pause()
        updatePlayButton()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        player?.release()
        super.onDestroy()
    }

    // ---------- Cargar ----------

    private fun copyToCache(uri: Uri, name: String): File {
        val f = File(work, "$name-${System.nanoTime()}")
        contentResolver.openInputStream(uri)!!.use { i -> f.outputStream().use { i.copyTo(it) } }
        return f
    }

    private fun loadVideo(uri: Uri) {
        status.text = "Abriendo el video…"
        lifecycleScope.launch {
            try {
                val f = withContext(Dispatchers.IO) { copyToCache(uri, "video") }
                val ms = withContext(Dispatchers.IO) { StickerMaker.videoDurationMs(f) }
                if (ms <= 0) throw StickerException("No pude leer ese video.")
                video?.delete()
                video = f; videoMs = ms
                startMs = 0; lengthMs = min(StickerMaker.MAX_MS, ms)
                val hasSound = withContext(Dispatchers.IO) { Audio.hasAudio(f) }
                useOtherSound = !hasSound
                buildEditor(hasSound)
                status.text = "Video de ${Conversation.fmt(ms)} cargado." + if (hasSound) "" else " No tiene sonido: elegí otro sonido más abajo."
            } catch (e: Exception) {
                status.text = e.message ?: "No pude abrir ese video."
            }
        }
    }

    private fun loadTikTok(link: String) {
        status.text = "Descargando el video de TikTok…"
        lifecycleScope.launch {
            try {
                val f = File(work, "tiktok-${System.nanoTime()}.mp4")
                withContext(Dispatchers.IO) { TikTok.download(this@EditorActivity, link, f) }
                loadVideo(Uri.fromFile(f))
            } catch (e: Exception) {
                status.text = (e as? StickerException)?.message ?: "No pude descargar ese video de TikTok."
            }
        }
    }

    private fun loadSound(uri: Uri) {
        lifecycleScope.launch {
            try {
                val f = withContext(Dispatchers.IO) { copyToCache(uri, "sonido") }
                if (!withContext(Dispatchers.IO) { Audio.hasAudio(f) }) throw StickerException("Ese archivo no tiene sonido.")
                otherSound?.delete()
                otherSound = f
                useOtherSound = true
                soundLabel?.text = "Sonido elegido: ${Conversation.fmt(Audio.durationMs(f))}. Si es más corto que la parte del video, se repite."
                refreshSoundButtons()
            } catch (e: Exception) {
                status.text = e.message ?: "No pude abrir ese sonido."
            }
        }
    }

    // ---------- Editor ----------

    private var soundLabel: TextView? = null
    private var ownSoundButton: MaterialButton? = null
    private var otherSoundButton: MaterialButton? = null

    private fun buildEditor(hasSound: Boolean) {
        editorBox.removeAllViews()
        player?.release()

        // Vista previa
        val p = ExoPlayer.Builder(this).build().also { player = it }
        p.setMediaItem(MediaItem.fromUri(Uri.fromFile(video!!)))
        p.prepare()
        val view = PlayerView(this).apply {
            player = p
            useController = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setBackgroundColor(0xFF000000.toInt())
        }
        editorBox.addView(FrameLayout(this).apply { addView(view) }, LinearLayout.LayoutParams(MATCH, dp(260)).apply { topMargin = dp(12) })
        playButton = editorBox.secondary("Reproducir la parte elegida") { togglePlay() }

        // Barra con dos topes
        editorBox.subtitle("Parte del video")
        rangeText = editorBox.live()
        val totalSec = videoMs / 1000f
        slider = RangeSlider(this).apply {
            valueFrom = 0f
            valueTo = max(totalSec, 0.5f)
            stepSize = 0f
            setMinSeparationValue(0.5f)
            values = listOf(0f, lengthMs / 1000f)
            setLabelFormatter { v -> Conversation.fmt((v * 1000).toLong()) }
            contentDescription = "Barra de recorte. Tope de inicio y tope de fin, separados como máximo 5 segundos."
            addOnChangeListener { s, _, fromUser ->
                if (!fromUser || updating) return@addOnChangeListener
                var a = s.values[0]; var b = s.values[1]
                if (b - a > 5f) {
                    // Se mueve el otro tope para no pasar de 5 segundos.
                    if (s.activeThumbIndex == 0 || s.focusedThumbIndex == 0) b = a + 5f else a = b - 5f
                }
                setRange((a * 1000).toLong(), ((b - a) * 1000).toLong(), from = "barra")
            }
        }
        editorBox.addView(slider, LinearLayout.LayoutParams(MATCH, dp(72)))

        // Alternativa con botones (más cómoda con TalkBack)
        startStepper = Stepper(editorBox, "Empieza en", "Empezar medio segundo antes", "Empezar medio segundo después",
            { Conversation.fmt(it) }, startMs, 0, max(0, videoMs - 500), 500) { v -> setRange(v, lengthMs, from = "inicio") }
        lengthStepper = Stepper(editorBox, "Dura", "Medio segundo menos", "Medio segundo más",
            { Conversation.fmt(it) }, lengthMs, 500, min(StickerMaker.MAX_MS, videoMs), 500) { v -> setRange(startMs, v, from = "duracion") }

        // Sonido
        editorBox.subtitle("Sonido")
        ownSoundButton = editorBox.secondary("") { if (hasSound) { useOtherSound = false; refreshSoundButtons() } }
        ownSoundButton?.isEnabled = hasSound
        otherSoundButton = editorBox.secondary("") {
            if (otherSound == null) pickSound.launch(arrayOf("audio/*", "video/*")) else { useOtherSound = true; refreshSoundButtons() }
        }
        editorBox.secondary("Elegir otro archivo de sonido") { pickSound.launch(arrayOf("audio/*", "video/*")) }
        soundLabel = editorBox.body("", muted = true)
        refreshSoundButtons()

        // Enviar
        editorBox.space(8)
        editorBox.primary("Mandar a mi chat de WhatsApp") { send() }
        setRange(startMs, lengthMs, from = "inicio")
    }

    private fun refreshSoundButtons() {
        val own = !useOtherSound
        ownSoundButton?.text = (if (own) "✓ " else "") + "Sonido del propio video"
        ownSoundButton?.contentDescription = "Sonido del propio video. " + when {
            ownSoundButton?.isEnabled == false -> "No disponible, el video no tiene sonido."
            own -> "Elegido."
            else -> "No elegido."
        }
        otherSoundButton?.text = (if (!own) "✓ " else "") + "Otro sonido (audio o video)"
        otherSoundButton?.contentDescription = "Otro sonido, de un audio o un video. " + when {
            otherSound == null -> "Todavía no elegiste ninguno."
            !own -> "Elegido."
            else -> "No elegido."
        }
    }

    /** Aplica un rango nuevo y actualiza barra, botones, texto y vista previa. */
    private fun setRange(start: Long, length: Long, from: String) {
        var s = start.coerceIn(0, max(0, videoMs - 500))
        var l = length.coerceIn(500, StickerMaker.MAX_MS)
        if (s + l > videoMs) { if (from == "inicio") l = videoMs - s else s = max(0, videoMs - l) }
        startMs = s; lengthMs = l
        updating = true
        if (from != "barra") slider?.values = listOf(s / 1000f, (s + l) / 1000f)
        startStepper?.let { it.value = s; it.refresh() }
        lengthStepper?.let { it.value = l; it.refresh() }
        updating = false
        rangeText?.text = "Desde ${Conversation.fmt(s)} hasta ${Conversation.fmt(s + l)}. Dura ${Conversation.fmt(l)}."
        player?.seekTo(s)
    }

    // ---------- Vista previa ----------

    private val loopCheck = object : Runnable {
        override fun run() {
            val p = player ?: return
            if (p.isPlaying && p.currentPosition >= startMs + lengthMs) {
                p.pause(); p.seekTo(startMs); updatePlayButton()
                return
            }
            handler.postDelayed(this, 50)
        }
    }

    private fun togglePlay() {
        val p = player ?: return
        if (p.isPlaying) { p.pause() } else {
            p.seekTo(startMs); p.play()
            handler.removeCallbacks(loopCheck); handler.post(loopCheck)
        }
        handler.postDelayed({ updatePlayButton() }, 100)
    }

    private fun updatePlayButton() {
        playButton?.text = if (player?.isPlaying == true) "Pausar" else "Reproducir la parte elegida"
    }

    // ---------- Enviar ----------

    private fun send() {
        val v = video ?: return
        if (!BotEngine.isLinked) { status.text = "Primero vinculá tu WhatsApp en la pantalla principal."; return }
        if (useOtherSound && otherSound == null) { status.text = "Elegí primero el otro sonido."; return }
        player?.pause()
        status.text = "Armando el sticker…"
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val st = if (useOtherSound) {
                        StickerMaker.make(v, otherSound, work, 0, lengthMs, repeat = Audio.durationMs(otherSound!!) < lengthMs,
                            visualStartMs = startMs, visualLengthMs = lengthMs) { msg -> runOnUiThread { status.text = msg } }
                    } else {
                        StickerMaker.make(v, null, work, startMs, lengthMs) { msg -> runOnUiThread { status.text = msg } }
                    }
                    runOnUiThread { status.text = "Mandando a WhatsApp…" }
                    BotEngine.sendSticker(st)
                }
                status.text = "Listo. El sticker está en tu chat contigo mismo de WhatsApp."
            } catch (e: Exception) {
                status.text = e.message ?: "No pude mandar el sticker."
            }
        }
    }
}
