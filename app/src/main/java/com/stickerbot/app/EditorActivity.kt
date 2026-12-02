package com.stickerbot.app

import android.content.Intent
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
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
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.slider.RangeSlider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.min

/**
 * Editor: elegís un video (o abrís el proceso actual del bot), marcás la parte (máximo 1 minuto)
 * con la barra de dos topes o con los botones − y +, elegís el sonido y lo mandás a tu chat de WhatsApp.
 * También acepta stickers (los que el bot recibió en el chat): ahí se elige solo el sonido y la duración.
 */
class EditorActivity : AppCompatActivity() {
    companion object {
        /** Extra del intent: abrir el proceso actual del bot. */
        const val EXTRA_PROCESO = "proceso"
    }

    private enum class Kind { VIDEO, STICKER }

    private val work by lazy { File(cacheDir, "editor").apply { mkdirs() } }
    private var visual: File? = null
    private var kind = Kind.VIDEO
    private var videoMs = 0L
    private var videoHasSound = false
    private var otherSound: File? = null
    private var otherSoundMs = 0L
    private var useOtherSound = false
    private var fromProcess = false

    private var startMs = 0L          // dónde empieza la parte del video
    private var lengthMs = StickerMaker.MAX_MS
    private var soundStartMs = 0L     // dónde empieza el otro sonido
    private var stickerText: StickerText? = null  // texto propio encima de la imagen
    private var textOverlay: ImageView? = null
    private var description = ""  // descripción del sticker (la lee TalkBack en WhatsApp)

    private lateinit var page: LinearLayout
    private lateinit var editorBox: LinearLayout
    private lateinit var status: TextView
    private var player: ExoPlayer? = null
    private var soundPlayer: ExoPlayer? = null
    private var stickerView: ImageView? = null
    private var slider: RangeSlider? = null
    private var rangeText: TextView? = null
    private var startStepper: Stepper? = null
    private var lengthStepper: Stepper? = null
    private var soundStartStepper: Stepper? = null
    private var soundStartBox: LinearLayout? = null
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
        fromProcess = intent?.getBooleanExtra(EXTRA_PROCESO, false) == true
        page.title(if (fromProcess) "Editar el proceso actual" else "Editor de stickers")
        page.body(if (fromProcess) "Esto es lo que estabas haciendo con el bot en el chat. Ajustalo y mandalo cuando quieras."
                  else "Elegí un video, un GIF o una foto, ponele sonido (hasta 1 minuto) y mandalo a tu chat de WhatsApp como sticker.")
        if (!fromProcess) page.primary("Elegir un video, GIF o foto") {
            pickVideo.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
        }
        status = page.live()
        editorBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        page.addView(editorBox)

        when {
            fromProcess -> loadProcess()
            // También se puede llegar compartiendo un video o un link de TikTok desde otra app.
            intent?.action == Intent.ACTION_SEND -> {
                val stream = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                val link = intent.getStringExtra(Intent.EXTRA_TEXT)?.let { Conversation.tiktokLink(it) }
                when {
                    stream != null -> loadVideo(stream)
                    link != null -> loadTikTok(link)
                    else -> status.text = "Eso que compartiste no es un video, GIF, foto ni link de TikTok."
                }
            }
        }
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    override fun onStop() {
        super.onStop()
        stopPreview()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        player?.release(); soundPlayer?.release()
        super.onDestroy()
    }

    // ---------- Cargar ----------

    private fun copyToCache(uri: Uri, name: String): File {
        val f = File(work, "$name-${System.nanoTime()}")
        contentResolver.openInputStream(uri)!!.use { i -> f.outputStream().use { i.copyTo(it) } }
        return f
    }

    /** Abre lo que el bot estaba haciendo: el mismo video o sticker, sonido y recorte. */
    private fun loadProcess() {
        val p = BotEngine.currentProcess(this)
        if (p == null) { status.text = "No hay ningún proceso del bot para editar."; return }
        lifecycleScope.launch {
            try {
                // Copia propia: el bot puede seguir con otra cosa mientras editás.
                val v = File(work, "proceso-visual-${System.nanoTime()}")
                val snd = p.sound?.let { File(work, "proceso-sonido-${System.nanoTime()}") }
                withContext(Dispatchers.IO) { p.visual.copyTo(v); p.sound?.copyTo(snd!!) }
                visual = v
                kind = if (p.kind == "sticker") Kind.STICKER else Kind.VIDEO
                videoMs = if (kind == Kind.VIDEO) withContext(Dispatchers.IO) { StickerMaker.videoDurationMs(v) } else 0
                videoHasSound = kind == Kind.VIDEO && p.visualHasSound
                otherSound = snd
                otherSoundMs = snd?.let { withContext(Dispatchers.IO) { Audio.durationMs(it) } } ?: 0
                useOtherSound = snd != null || !videoHasSound
                lengthMs = p.length.coerceIn(500, StickerMaker.MAX_MS)
                if (p.ownSound) startMs = p.start else soundStartMs = p.start
                buildEditor()
                status.text = p.summary
            } catch (e: Exception) {
                status.text = "No pude abrir el proceso: ${e.message}"
            }
        }
    }

    private fun loadVideo(uri: Uri) {
        status.text = "Abriendo…"
        lifecycleScope.launch {
            try {
                val f = withContext(Dispatchers.IO) { copyToCache(uri, "video") }
                // GIF, foto o sticker: no tiene sonido propio, se elige uno.
                val k = withContext(Dispatchers.IO) { StickerMaker.kindOf(f) }
                if (k != StickerMaker.Kind.VIDEO) {
                    visual = f; kind = Kind.STICKER; videoMs = 0; videoHasSound = false
                    startMs = 0; lengthMs = StickerMaker.MAX_MS
                    useOtherSound = true
                    buildEditor()
                    val what = when (k) { StickerMaker.Kind.GIF -> "GIF animado"; StickerMaker.Kind.ANIMATED_WEBP -> "Sticker animado"; else -> "Foto" }
                    status.text = "$what cargado. Ahora elegí el sonido más abajo."
                    return@launch
                }
                val ms = withContext(Dispatchers.IO) { StickerMaker.videoDurationMs(f) }
                if (ms <= 0) throw StickerException("No pude leer ese video.")
                visual = f; kind = Kind.VIDEO; videoMs = ms
                startMs = 0; lengthMs = min(StickerMaker.MAX_MS, ms)
                videoHasSound = withContext(Dispatchers.IO) { Audio.hasAudio(f) }
                useOtherSound = !videoHasSound
                buildEditor()
                status.text = "Video de ${Conversation.fmt(ms)} cargado." + if (videoHasSound) "" else " No tiene sonido: elegí otro sonido más abajo."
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
                otherSound = f
                otherSoundMs = withContext(Dispatchers.IO) { Audio.durationMs(f) }
                soundStartMs = 0
                useOtherSound = true
                prepareSoundPlayer()
                // GIF, foto o sticker: por defecto el sticker dura lo que el sonido (hasta 1 minuto).
                // Un video ya tiene su duración: la de la parte elegida.
                if (kind != Kind.VIDEO && visual != null) setRange(0, min(StickerMaker.MAX_MS, otherSoundMs), from = "duracion")
                refreshSound()
                status.text = "Sonido elegido: ${Conversation.fmt(otherSoundMs)}."
            } catch (e: Exception) {
                status.text = e.message ?: "No pude abrir ese sonido."
            }
        }
    }

    // ---------- Armar la pantalla ----------

    private var soundLabel: TextView? = null
    private var ownSoundButton: MaterialButton? = null
    private var otherSoundButton: MaterialButton? = null

    private fun buildEditor() {
        editorBox.removeAllViews()
        player?.release(); player = null
        stickerView = null; slider = null; startStepper = null

        // Vista previa
        val previewBox = FrameLayout(this).apply { setBackgroundColor(0xFF000000.toInt()) }
        if (kind == Kind.VIDEO) {
            val p = ExoPlayer.Builder(this).build().also { player = it }
            p.setMediaItem(MediaItem.fromUri(Uri.fromFile(visual!!)))
            p.prepare()
            p.seekTo(startMs)
            previewBox.addView(PlayerView(this).apply {
                player = p; useController = false
                resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            })
        } else {
            val iv = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                contentDescription = "Vista previa del sticker"
                setImageDrawable(ImageDecoder.decodeDrawable(ImageDecoder.createSource(visual!!)))
            }
            stickerView = iv
            previewBox.addView(iv)
        }
        // Texto propio, encima de la vista previa (igual que va a quedar en el sticker).
        textOverlay = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_XY
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        previewBox.addView(textOverlay, FrameLayout.LayoutParams(MATCH, MATCH))
        refreshTextOverlay()
        // Cuadrada, recortada igual que el sticker.
        editorBox.addView(previewBox, LinearLayout.LayoutParams(dp(260), dp(260)).apply { topMargin = dp(12); gravity = android.view.Gravity.CENTER_HORIZONTAL })
        prepareSoundPlayer()
        playButton = editorBox.secondary("Reproducir cómo va a quedar") { togglePlay() }

        if (kind == Kind.VIDEO) {
            // Barra con dos topes
            editorBox.subtitle("Parte del video")
            rangeText = editorBox.live()
            slider = windowSlider(videoMs, startMs,
                "Barra de recorte del video. Los dos topes se mueven juntos; la distancia entre ellos es la duración del sticker.") { v ->
                setRange(v, lengthMs, from = "barra")
            }
            editorBox.addView(slider, LinearLayout.LayoutParams(MATCH, dp(72)))
            // Alternativa con botones (más cómoda con TalkBack)
            startStepper = Stepper(editorBox, "Empieza en", "Empezar medio segundo antes", "Empezar medio segundo después",
                { Conversation.fmt(it) }, startMs, 0, max(0, videoMs - 500), 500, bigStep = 5000) { v -> setRange(v, lengthMs, from = "inicio") }
        } else {
            editorBox.subtitle("Duración")
            rangeText = editorBox.live()
        }
        val maxLen = if (kind == Kind.VIDEO) min(StickerMaker.MAX_MS, videoMs) else StickerMaker.MAX_MS
        lengthStepper = Stepper(editorBox, "Dura", "Medio segundo menos", "Medio segundo más",
            { Conversation.fmt(it) }, lengthMs, 500, maxLen, 500, bigStep = 5000) { v -> setRange(startMs, v, from = "duracion") }

        // Sonido
        editorBox.subtitle("Sonido")
        ownSoundButton = editorBox.secondary("") { if (videoHasSound) { useOtherSound = false; refreshSound() } }
        ownSoundButton?.visibility = if (kind == Kind.VIDEO) View.VISIBLE else View.GONE
        ownSoundButton?.isEnabled = videoHasSound
        otherSoundButton = editorBox.secondary("") {
            if (otherSound == null) pickSound.launch(arrayOf("audio/*", "video/*")) else { useOtherSound = true; refreshSound() }
        }
        editorBox.secondary("Elegir otro archivo de sonido") { pickSound.launch(arrayOf("audio/*", "video/*")) }
        soundLabel = editorBox.body("", muted = true)
        soundStartBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        editorBox.addView(soundStartBox)

        // Texto propio
        editorBox.subtitle("Texto")
        editorBox.textControls(stickerText) { t -> stickerText = t; refreshTextOverlay() }

        // Descripción (no se ve: la leen los lectores de pantalla)
        editorBox.subtitle("Descripción")
        editorBox.descriptionField(description) { description = it }
        editorBox.authorField()

        // Pasar al editor de pistas con lo que hay ahora
        editorBox.secondary("🎚️ Abrir en el editor de pistas") {
            stopPreview()
            val v = visual ?: return@secondary
            // Si es el proceso del bot con varias cosas, el editor de pistas lo abre entero.
            if (fromProcess && BotEngine.currentProcess(this)?.extras?.isNotEmpty() == true) {
                startActivity(Intent(this, TracksActivity::class.java).putExtra(TracksActivity.EXTRA_PROCESO, true)
                    .putExtra(TracksActivity.EXTRA_DESCRIPCION, description)
                    .also { i -> stickerText?.putIn(i) }); return@secondary
            }
            startActivity(TracksActivity.intentFrom(this, v, kind == Kind.STICKER, startMs, lengthMs,
                ownSound = !useOtherSound, sound = otherSound, soundStart = soundStartMs,
                repeat = otherSoundMs - soundStartMs < lengthMs)
                .putExtra(TracksActivity.EXTRA_DESCRIPCION, description).also { i -> stickerText?.putIn(i) })
        }

        // Enviar
        editorBox.space(8)
        sendButton = editorBox.primary(SEND_TEXT) { send() }
        // Barra de progreso y estado del envío, justo debajo del botón (así se ve y se escucha qué está pasando).
        sendProgress = LinearProgressIndicator(this).apply {
            max = 100
            trackCornerRadius = dp(4)
            trackThickness = dp(8)
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO // el texto de abajo ya lo cuenta
        }
        editorBox.addView(sendProgress, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(12) })
        sendStatus = editorBox.live()
        setRange(startMs, lengthMs, from = "inicio")
        refreshSound()
    }

    private var overlayJob: kotlinx.coroutines.Job? = null

    /** Redibuja el texto encima de la vista previa (un poco después de escribir, para no hacerlo en cada letra). */
    private fun refreshTextOverlay() {
        overlayJob?.cancel()
        val t = stickerText
        if (t == null || t.isEmpty) { textOverlay?.setImageDrawable(null); return }
        overlayJob = lifecycleScope.launch {
            kotlinx.coroutines.delay(150)
            val bmp = withContext(Dispatchers.Default) { t.layer(StickerMaker.SIZE) }
            textOverlay?.setImageBitmap(bmp)
        }
    }

    /** Botones de sonido + «El sonido empieza en», que solo aparece si el otro sonido es más largo que el sticker. */
    private fun refreshSound() {
        val own = !useOtherSound
        ownSoundButton?.text = (if (own) "✓ " else "") + "Sonido del propio video"
        ownSoundButton?.contentDescription = "Sonido del propio video. " + when {
            ownSoundButton?.isEnabled == false -> "No disponible, el video no tiene sonido."
            own -> "Elegido."
            else -> "No elegido."
        }
        val otherName = if (kind == Kind.VIDEO) "Otro sonido (audio o video)" else "Sonido (audio o video)"
        otherSoundButton?.text = (if (!own) "✓ " else "") + otherName
        otherSoundButton?.contentDescription = "$otherName. " + when {
            otherSound == null -> "Todavía no elegiste ninguno."
            !own -> "Elegido."
            else -> "No elegido."
        }
        soundLabel?.text = when {
            !useOtherSound || otherSound == null -> ""
            otherSoundMs < lengthMs -> "El sonido dura ${Conversation.fmt(otherSoundMs)}, menos que el sticker: se repite hasta completarlo."
            else -> "El sonido dura ${Conversation.fmt(otherSoundMs)}."
        }
        val box = soundStartBox ?: return
        box.removeAllViews()
        soundStartStepper = null; soundSlider = null; soundRangeText = null
        if (useOtherSound && otherSound != null && otherSoundMs > lengthMs + 300) {
            box.subtitle("Parte del sonido")
            soundRangeText = box.live()
            soundSlider = windowSlider(otherSoundMs, soundStartMs,
                "Barra de recorte del sonido. Los dos topes se mueven juntos; la distancia entre ellos es la duración del sticker.") { v ->
                setSoundStart(v)
            }
            box.addView(soundSlider, LinearLayout.LayoutParams(MATCH, dp(72)))
            soundStartStepper = Stepper(box, "El sonido empieza en", "Medio segundo antes", "Medio segundo después",
                { Conversation.fmt(it) }, soundStartMs, 0, max(0, otherSoundMs - lengthMs), 500, bigStep = 5000) { v -> setSoundStart(v) }
            setSoundStart(soundStartMs)
        }
    }

    private var soundSlider: RangeSlider? = null
    private var soundRangeText: TextView? = null

    /** Mueve la parte elegida del sonido, manteniendo la duración del sticker. */
    private fun setSoundStart(start: Long) {
        val s = start.coerceIn(0, max(0, otherSoundMs - lengthMs))
        soundStartMs = s
        updating = true
        soundSlider?.values = listOf(s / 1000f, min(s + lengthMs, otherSoundMs) / 1000f)
        soundStartStepper?.let { it.max = max(0, otherSoundMs - lengthMs); it.value = s; it.refresh() }
        updating = false
        soundRangeText?.text = "Sonido desde ${Conversation.fmt(s)} hasta ${Conversation.fmt(s + lengthMs)}."
    }

    /**
     * Barra de dos topes que se mueven juntos: la distancia entre ellos es siempre la duración del sticker
     * (se cambia con «Dura»). Al mover cualquiera de los dos, el otro se corre lo mismo.
     */
    private fun windowSlider(totalMs: Long, start: Long, description: String, onMove: (Long) -> Unit): RangeSlider =
        RangeSlider(this).apply {
            valueFrom = 0f
            valueTo = max(totalMs / 1000f, 0.5f)
            stepSize = 0f
            setMinSeparationValue(0.5f)
            values = listOf(start / 1000f, min(start + lengthMs, totalMs) / 1000f)
            setLabelFormatter { v -> Conversation.fmt((v * 1000).toLong()) }
            contentDescription = description
            addOnChangeListener { sl, _, fromUser ->
                if (!fromUser || updating) return@addOnChangeListener
                val len = lengthMs / 1000f
                val thumb = if (sl.activeThumbIndex >= 0) sl.activeThumbIndex else sl.focusedThumbIndex
                val a = (if (thumb == 1) sl.values[1] - len else sl.values[0]).coerceIn(0f, max(0f, valueTo - len))
                onMove((a * 1000).toLong())
            }
        }

    /** Aplica un rango nuevo y actualiza barra, botones, texto y vista previa. */
    private fun setRange(start: Long, length: Long, from: String) {
        var s = start
        var l = length.coerceIn(500, StickerMaker.MAX_MS)
        if (kind == Kind.VIDEO) {
            l = min(l, videoMs)
            s = s.coerceIn(0, max(0, videoMs - l)) // la duración se respeta: se corre el inicio
        } else s = 0
        startMs = s; lengthMs = l
        updating = true
        slider?.values = listOf(s / 1000f, (s + l) / 1000f)
        startStepper?.let { it.max = max(0, videoMs - l); it.value = s; it.refresh() }
        lengthStepper?.let { it.value = l; it.refresh() }
        updating = false
        rangeText?.text = if (kind == Kind.VIDEO) "Desde ${Conversation.fmt(s)} hasta ${Conversation.fmt(s + l)}. Dura ${Conversation.fmt(l)}."
                          else "El sticker dura ${Conversation.fmt(l)}."
        player?.seekTo(s)
        if (from == "duracion") refreshSound()
    }

    // ---------- Vista previa (imagen y sonido juntos) ----------

    private fun prepareSoundPlayer() {
        soundPlayer?.release(); soundPlayer = null
        val snd = otherSound ?: return
        soundPlayer = ExoPlayer.Builder(this).build().apply { setMediaItem(MediaItem.fromUri(Uri.fromFile(snd))); prepare() }
    }

    private var previewEndsAt = 0L

    private val loopCheck = object : Runnable {
        override fun run() {
            if (System.currentTimeMillis() >= previewEndsAt) { stopPreview(); return }
            // Sonido corto: se repite, igual que en el sticker.
            soundPlayer?.let { sp -> if (!sp.isPlaying && useOtherSound) { sp.seekTo(soundStartMs); sp.play() } }
            // Video más corto que el sticker: vuelve al principio de la parte.
            player?.let { p -> if (p.currentPosition >= startMs + lengthMs || p.playbackState == androidx.media3.common.Player.STATE_ENDED) { p.seekTo(startMs); p.play() } }
            handler.postDelayed(this, 50)
        }
    }

    private fun togglePlay() {
        if (previewEndsAt > System.currentTimeMillis()) { stopPreview(); return }
        val withOther = useOtherSound && otherSound != null
        player?.let { p -> p.volume = if (withOther) 0f else 1f; p.seekTo(startMs); p.play() }
        if (withOther) soundPlayer?.let { it.seekTo(soundStartMs); it.play() }
        (stickerView?.drawable as? AnimatedImageDrawable)?.start()
        previewEndsAt = System.currentTimeMillis() + lengthMs
        handler.removeCallbacks(loopCheck); handler.post(loopCheck)
        playButton?.text = "Pausar"
    }

    private fun stopPreview() {
        previewEndsAt = 0
        handler.removeCallbacks(loopCheck)
        player?.pause(); player?.seekTo(startMs)
        soundPlayer?.pause()
        (stickerView?.drawable as? AnimatedImageDrawable)?.stop()
        playButton?.text = "Reproducir cómo va a quedar"
    }

    // ---------- Enviar ----------

    private var sendButton: MaterialButton? = null
    private var sendProgress: LinearProgressIndicator? = null
    private var sendStatus: TextView? = null
    private var sending = false
    private val SEND_TEXT = "Mandar a mi chat de WhatsApp"

    /** Muestra en qué etapa va el envío: texto (que TalkBack lee) y barra con el porcentaje aproximado. */
    private fun showProgress(msg: String, percent: Int?) {
        sendStatus?.text = msg
        sendProgress?.let { bar ->
            bar.visibility = View.VISIBLE
            if (percent == null) bar.isIndeterminate = true
            else { if (bar.isIndeterminate) bar.isIndeterminate = false; bar.setProgressCompat(percent, true) }
        }
    }

    /** Porcentaje aproximado según el mensaje de cada etapa de StickerMaker. */
    private fun percentFor(msg: String): Int? {
        Regex("cuadro (\\d+) de (\\d+)").find(msg)?.let { m ->
            val (i, n) = m.destructured
            return 15 + 45 * i.toInt() / maxOf(1, n.toInt())
        }
        Regex("intento (\\d+)").find(msg)?.let { return minOf(80, 60 + 4 * it.groupValues[1].toInt()) }
        return when {
            msg.startsWith("Preparando el sonido") -> 5
            msg.startsWith("Preparando la imagen") -> 12
            msg.startsWith("Achicando") -> 40
            msg.startsWith("Preparando el audio") -> 82
            else -> null
        }
    }

    private fun setSending(on: Boolean) {
        sending = on
        sendButton?.isEnabled = !on
        sendButton?.text = if (on) "Mandando…" else SEND_TEXT
    }

    private fun send() {
        if (sending) return // ya se está mandando: no hacer nada si se toca de nuevo
        val v = visual ?: return
        val testBuild = applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        if (!BotEngine.isLinked && !testBuild) { sendStatus?.text = "Primero vinculá tu WhatsApp en la pantalla principal."; return }
        if (useOtherSound && otherSound == null) { sendStatus?.text = "Elegí primero el sonido."; return }
        stopPreview()
        setSending(true)
        showProgress("Armando el sticker…", 0)
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val progress: (String) -> Unit = { msg -> runOnUiThread { showProgress(msg, percentFor(msg)) } }
                    val st = if (useOtherSound) {
                        val repeat = otherSoundMs - soundStartMs < lengthMs
                        if (kind == Kind.VIDEO) StickerMaker.make(v, otherSound, work, soundStartMs, lengthMs, repeat,
                            visualStartMs = startMs, visualLengthMs = lengthMs, text = stickerText, progress = progress)
                        else StickerMaker.make(v, otherSound, work, soundStartMs, lengthMs, repeat, text = stickerText, progress = progress)
                    } else {
                        StickerMaker.make(v, null, work, startMs, lengthMs, text = stickerText, progress = progress)
                    }
                    runOnUiThread { showProgress("Mandando a WhatsApp…", 90) }
                    BotEngine.sendSticker(st, stickerDescription(description, stickerText), StickerAuthor.get(this@EditorActivity))
                }
                if (fromProcess) BotEngine.finishProcessInApp()
                showProgress("Listo. El sticker está en tu chat contigo mismo de WhatsApp.", 100)
            } catch (e: Exception) {
                sendProgress?.visibility = View.GONE
                val msg = e.message ?: "No pude mandar el sticker."
                sendStatus?.text = if (msg.contains("de nuevo")) msg else "$msg Podés probar de nuevo."
            } finally {
                setSending(false)
            }
        }
    }
}
