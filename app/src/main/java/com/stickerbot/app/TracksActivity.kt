package com.stickerbot.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.AnimatedImageDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaRecorder
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.min
import com.google.android.material.R as M

/**
 * Editor de pistas: una imagen (video, sticker o foto) y varios sonidos que suenan juntos.
 *
 * Pantallas cortas, una por cosa:
 * - Inicio: escuchar, duración, una tarjeta por pista, agregar un sonido y mandar.
 * - Un sonido: preguntas simples (¿cuándo empieza?, ¿qué parte?, ¿cuánto suena?, volumen), primero de oído.
 * - Imagen: cambiarla y elegir desde dónde empieza el video.
 * - Agregar un sonido: archivo, micrófono o el sonido del video.
 */
class TracksActivity : AppCompatActivity() {
    companion object {
        const val MAX_TRACKS = 6

        // Extras para abrir con lo que había en el editor simple.
        private const val X_VISUAL = "visual"
        private const val X_KIND = "kind"
        private const val X_VSTART = "vstart"
        private const val X_LENGTH = "length"
        private const val X_OWN_SOUND = "ownSound"
        private const val X_SOUND = "sound"
        private const val X_SOUND_START = "soundStart"
        private const val X_REPEAT = "repeat"

        fun intentFrom(ctx: Context, visual: File, isSticker: Boolean, visualStart: Long, length: Long,
                       ownSound: Boolean, sound: File?, soundStart: Long, repeat: Boolean): Intent =
            Intent(ctx, TracksActivity::class.java)
                .putExtra(X_VISUAL, visual.path).putExtra(X_KIND, if (isSticker) "sticker" else "video")
                .putExtra(X_VSTART, visualStart).putExtra(X_LENGTH, length)
                .putExtra(X_OWN_SOUND, ownSound).putExtra(X_SOUND, sound?.path)
                .putExtra(X_SOUND_START, soundStart).putExtra(X_REPEAT, repeat)
    }

    private enum class Kind { VIDEO, STILL }
    private enum class Screen { INICIO, PISTA, IMAGEN, AGREGAR }

    private val work by lazy { File(cacheDir, "pistas").apply { mkdirs() } }
    private var visual: File? = null
    private var kind = Kind.VIDEO
    private var videoMs = 0L
    private var videoHasSound = false
    private var videoStartMs = 0L
    private var stillLabel = "Foto" // qué es la imagen cuando no es un video: GIF animado, sticker o foto
    private var stickerMs = StickerMaker.MAX_MS
    private val tracks = mutableListOf<Track>()

    private var screen = Screen.INICIO
    private var current: Track? = null // el sonido abierto en la pantalla PISTA

    private lateinit var scroll: ScrollView
    private lateinit var page: LinearLayout
    private var status: TextView? = null
    private var statusText = ""
    private var timeline: TimelineView? = null
    private var playButton: MaterialButton? = null
    private var soloButton: MaterialButton? = null
    private var markButton: MaterialButton? = null
    private var earButton: MaterialButton? = null
    private var videoEarButton: MaterialButton? = null
    private var playerView: PlayerView? = null
    private var stickerView: ImageView? = null
    private val homeCards = LinkedHashMap<Track?, MaterialCardView>()

    private var player: ExoPlayer? = null      // imagen del video (muda, salvo al elegir de oído su comienzo)
    private var earPlayer: ExoPlayer? = null   // un archivo de sonido entero, para buscar la parte de oído
    private var audio: AudioTrack? = null      // la mezcla
    private val handler = Handler(Looper.getMainLooper())

    private val pickVisual = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> uri?.let { loadVisual(it) } }
    private val pickSound = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { addSoundFile(it) } }
    private val askMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startRecording() else say("Sin permiso del micrófono no puedo grabar.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        BotEngine.init(this)
        page = column()
        scroll = ScrollView(this).apply { addView(page); isFillViewport = true }
        withToolbar(scroll, back = true)
        supportActionBar?.setDisplayShowTitleEnabled(false)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { goBack() }
        })
        if (intent?.hasExtra(X_VISUAL) == true) loadFromSimpleEditor() else show(Screen.INICIO)
    }

    override fun onSupportNavigateUp(): Boolean { goBack(); return true }

    private fun goBack() {
        if (screen == Screen.INICIO) finish() else show(Screen.INICIO, announce = "Editor de pistas")
    }

    override fun onStop() {
        super.onStop()
        stopAll()
        if (recorder != null) stopRecording()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        player?.release(); earPlayer?.release(); audio?.release()
        super.onDestroy()
    }

    /** Mensaje de estado (TalkBack lo lee). Se conserva al cambiar de pantalla. */
    private fun say(msg: String) {
        statusText = msg
        status?.text = msg
    }

    // ---------- Nombres y resúmenes ----------

    private fun trackTitle(t: Track): String =
        if (t.followsVideo) "Sonido del video" else "Sonido ${tracks.indexOf(t) + 1}: ${t.name}"

    private fun volumeText(t: Track) = if (t.volume == 0) "muda" else "volumen ${t.volume} %"

    private fun summary(t: Track): String {
        if (t.followsVideo) return "Suena junto con la imagen, ${volumeText(t)}."
        if (t.atMs >= stickerMs) return "Empieza después de que termina el sticker: no se escucha."
        val end = t.endMs(stickerMs)
        return "Empieza en ${Conversation.fmt(t.atMs)} y termina en ${Conversation.fmt(end)}" +
            (if (t.loop) ", repitiéndose" else "") + ", ${volumeText(t)}."
    }

    private fun imageSummary(): String = when {
        visual == null -> "Todavía no elegiste ninguna."
        kind == Kind.VIDEO -> "Video de ${Conversation.fmt(videoMs)}, empieza en ${Conversation.fmt(videoStartMs)}."
        else -> "$stillLabel."
    }

    // ---------- Pantallas ----------

    private fun show(s: Screen, announce: String? = null) {
        stopAll()
        screen = s
        page.removeAllViews()
        status = null; timeline = null; playButton = null; soloButton = null
        markButton = null; earButton = null; videoEarButton = null; recordButton = null
        sendButton = null; sendProgress = null; sendStatus = null
        homeCards.clear()
        playerView?.player = null; playerView = null; stickerView = null; poster = null
        when (s) {
            Screen.INICIO -> home()
            Screen.PISTA -> current?.takeIf { it in tracks }?.let { trackScreen(it) } ?: run { screen = Screen.INICIO; home() }
            Screen.IMAGEN -> imageScreen()
            Screen.AGREGAR -> addScreen()
        }
        scroll.scrollTo(0, 0)
        announce?.let { page.announceForAccessibility(it) }
    }

    /** Muestra el último aviso una sola vez: en la pantalla siguiente ya no aparece. */
    private fun addStatus() {
        status = page.live(statusText)
        statusText = ""
    }

    private fun addPreview(withTimeline: Boolean) {
        val v = visual ?: return
        val box = FrameLayout(this).apply { setBackgroundColor(0xFF000000.toInt()) }
        if (kind == Kind.VIDEO) {
            val p = player ?: return
            playerView = PlayerView(this).apply {
                player = p; useController = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }
            box.addView(playerView)
            // Quieto, el reproductor no dibuja nada: encima va una foto del cuadro donde empieza el video.
            poster = ImageView(this).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                setBackgroundColor(0xFF000000.toInt())
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            box.addView(poster)
            updatePoster()
        } else {
            val iv = ImageView(this).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                setImageDrawable(ImageDecoder.decodeDrawable(ImageDecoder.createSource(v)))
            }
            stickerView = iv; box.addView(iv)
        }
        page.addView(box, LinearLayout.LayoutParams(MATCH, dp(220)).apply { topMargin = dp(12) })
        if (withTimeline) {
            timeline = TimelineView(this).also { page.addView(it, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) }) }
        }
    }

    private var poster: ImageView? = null

    /** Foto del cuadro donde empieza el video. */
    private fun updatePoster() {
        val iv = poster ?: return
        val v = visual ?: return
        val at = videoStartMs
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) {
                try {
                    android.media.MediaMetadataRetriever().use { r ->
                        r.setDataSource(v.path)
                        r.getScaledFrameAtTime(at * 1000, android.media.MediaMetadataRetriever.OPTION_CLOSEST, 720, 720)
                    }
                } catch (e: Exception) { null }
            }
            if (bmp != null && poster === iv) iv.setImageBitmap(bmp)
        }
    }

    /** Pantalla principal: escuchar, duración, pistas, agregar y mandar. */
    private fun home() {
        page.title("Editor de pistas")
        addStatus()
        addPreview(withTimeline = true)
        playButton = page.primary(PLAY_TEXT) { togglePlay() }

        Stepper(page, "El sticker dura", "Medio segundo menos", "Medio segundo más", { Conversation.fmt(it) },
            stickerMs, 500, StickerMaker.MAX_MS, 500) { v ->
            stickerMs = v
            refreshHomeCards(); timeline?.refresh()
        }

        page.subtitle("Pistas")
        page.body("Tocá una pista para ajustarla.", muted = true)
        homeCards[null] = page.colorCard("🖼️", "Imagen", imageSummary(), Palette.VIOLETA) {
            show(Screen.IMAGEN, announce = "Imagen")
        }
        val colors = intArrayOf(Palette.AZUL, Palette.NARANJA, Palette.VERDE, Palette.ROSA, Palette.TURQUESA, Palette.AMBAR)
        tracks.forEachIndexed { i, t ->
            homeCards[t] = page.colorCard(if (t.followsVideo) "🎬" else "🎵", trackTitle(t), summary(t), colors[i % colors.size]) {
                current = t; show(Screen.PISTA, announce = trackTitle(t))
            }
        }
        if (tracks.size < MAX_TRACKS) page.colorCard("➕", "Agregar un sonido", "Un audio, un video o una grabación.", Palette.GRIS) {
            show(Screen.AGREGAR, announce = "Agregar un sonido")
        }

        page.space(8)
        sendButton = page.primary(if (sending) "Mandando…" else SEND_TEXT) { send() }.apply { isEnabled = !sending }
        sendProgress = LinearProgressIndicator(this).apply {
            max = 100; trackCornerRadius = dp(4); trackThickness = dp(8); visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        page.addView(sendProgress, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(12) })
        sendStatus = page.live()
    }

    /** Actualiza el texto de las tarjetas de inicio (por ejemplo, al cambiar la duración). */
    private fun refreshHomeCards() {
        for ((t, card) in homeCards) {
            val detail = if (t == null) imageSummary() else summary(t)
            card.contentDescription = (if (t == null) "Imagen" else trackTitle(t)) + ". " + detail
            ((card.getChildAt(0) as? LinearLayout)?.getChildAt(1) as? LinearLayout)?.let { texts ->
                (texts.getChildAt(1) as? TextView)?.text = detail
            }
        }
    }

    /** Pantalla de un sonido. */
    private fun trackScreen(t: Track) {
        page.title(trackTitle(t))
        val sum = page.live(summary(t))
        addStatus()
        val changed = { sum.text = summary(t) }
        soloButton = page.secondary(SOLO_TEXT) { toggleSolo(t) }

        if (t.followsVideo) {
            page.body("Este sonido va siempre junto con la imagen, así que no se mueve. Podés cambiarle el volumen o quitarlo.")
        } else {
            // ¿Cuándo empieza?
            page.subtitle("¿Cuándo empieza a sonar?")
            page.body("Tocá el botón de oído: suena el sticker sin este sonido. Cuando llegue el momento, tocá el mismo botón otra vez.", muted = true)
            lateinit var atStepper: Stepper
            markButton = page.primary(MARK_TEXT) { markEntry(t) { atStepper.value = t.atMs; atStepper.refresh(); changed() } }
            atStepper = Stepper(page, "Empieza en", "Una décima antes", "Una décima después", { Conversation.fmt(it) },
                t.atMs, 0, max(0, stickerMs - 100), 100) { v -> t.atMs = v; changed() }

            // ¿Qué parte del audio? (solo si el audio es más largo que el sticker)
            if (t.sourceMs > stickerMs + 300) {
                page.subtitle("¿Qué parte del audio?")
                page.body("El audio dura ${Conversation.fmt(t.sourceMs)}. Tocá el botón de oído: suena el audio y tocás el mismo botón cuando empiece la parte que querés.", muted = true)
                lateinit var cutStepper: Stepper
                earButton = page.primary(EAR_TEXT) { findCutByEar(t) { cutStepper.value = t.cutStartMs; cutStepper.refresh(); changed() } }
                cutStepper = Stepper(page, "Toma el audio desde", "Medio segundo antes", "Medio segundo después", { Conversation.fmt(it) },
                    t.cutStartMs, 0, max(0, t.sourceMs - 100), 500) { v -> t.cutStartMs = v; changed() }
            }

            // ¿Cuánto suena?
            page.subtitle("¿Cuánto suena?")
            val maxLen = max(500, min(StickerMaker.MAX_MS, t.sourceMs))
            Stepper(page, "Suena durante", "Medio segundo menos", "Medio segundo más", { Conversation.fmt(it) },
                t.lengthMs, min(500, maxLen), maxLen, 500) { v -> t.lengthMs = v; changed() }
            val loopBtn = page.secondary("") {}
            fun paintLoop() {
                loopBtn.text = if (t.loop) "🔁 Se repite hasta el final: sí" else "🔁 Se repite hasta el final: no"
                loopBtn.contentDescription = "Repetir hasta el final del sticker. " + if (t.loop) "Sí." else "No."
            }
            paintLoop()
            loopBtn.setOnClickListener { t.loop = !t.loop; paintLoop(); changed() }
        }

        page.subtitle("Volumen")
        Stepper(page, "Volumen", "Bajar el volumen", "Subir el volumen", { if (it == 0L) "Muda" else "$it %" },
            t.volume.toLong(), 0, 200, 10) { v -> t.volume = v.toInt(); changed() }

        page.space(8)
        page.secondary("🗑️ Quitar este sonido") {
            confirm("¿Quitar «${trackTitle(t)}»?", "Quitar") {
                tracks.remove(t)
                say("Sonido quitado. Quedan ${tracksText()}.")
                show(Screen.INICIO, announce = "Sonido quitado")
            }
        }
        page.primary("✓ Listo, volver") { show(Screen.INICIO, announce = "Editor de pistas") }
    }

    /** Pantalla de la imagen. */
    private fun imageScreen() {
        page.title("Imagen")
        page.body(imageSummary())
        addStatus()
        addPreview(withTimeline = false)
        page.secondary(if (visual == null) "Elegir un video, GIF o foto" else "Cambiar por otro video, GIF o foto") {
            pickVisual.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
        }
        if (visual != null && kind == Kind.VIDEO && videoMs > 600) {
            page.subtitle("¿Desde dónde empieza el video?")
            page.body("Tocá el botón de oído: suena el video con su sonido. Tocá el mismo botón cuando llegue la parte que querés.", muted = true)
            lateinit var st: Stepper
            videoEarButton = page.primary(VIDEO_EAR_TEXT) { videoStartByEar { st.value = videoStartMs; st.refresh(); updatePoster() } }
            st = Stepper(page, "El video empieza en", "Medio segundo antes", "Medio segundo después", { Conversation.fmt(it) },
                videoStartMs, 0, max(0, videoMs - 500), 500) { v -> videoStartMs = v; player?.seekTo(v); updatePoster() }
        }
        page.space(8)
        page.primary("✓ Listo, volver") { show(Screen.INICIO, announce = "Editor de pistas") }
    }

    /** Pantalla para agregar un sonido. */
    private fun addScreen() {
        page.title("Agregar un sonido")
        addStatus()
        page.colorCard("🎵", "Un audio o video del teléfono", "Música, nota de voz o el sonido de otro video.", Palette.AZUL) {
            pickSound.launch(arrayOf("audio/*", "video/*"))
        }
        recordButton = page.primary(if (recorder != null) STOP_REC_TEXT else REC_TEXT) { toggleRecording() }
        page.body("Grabás hasta 30 segundos. Tocá el mismo botón para parar.", muted = true)
        val v = visual
        if (v != null && kind == Kind.VIDEO && videoHasSound && tracks.none { it.followsVideo }) {
            page.colorCard("🎬", "El sonido del video", "Lo vuelve a poner, junto con la imagen.", Palette.VIOLETA) {
                lifecycleScope.launch {
                    val t = videoTrack(v)
                    tracks.add(0, t)
                    say("Volvió el sonido del video.")
                    current = t; show(Screen.PISTA, announce = "Sonido del video agregado")
                }
            }
        }
        page.space(8)
        page.secondary("Volver") { show(Screen.INICIO, announce = "Editor de pistas") }
    }

    // ---------- Cargar ----------

    private fun copyToCache(uri: Uri, name: String): File {
        val f = File(work, "$name-${System.nanoTime()}")
        contentResolver.openInputStream(uri)!!.use { i -> f.outputStream().use { i.copyTo(it) } }
        return f
    }

    private fun loadFromSimpleEditor() {
        val i = intent
        val v = File(i.getStringExtra(X_VISUAL)!!)
        val sticker = i.getStringExtra(X_KIND) == "sticker"
        say("Abriendo lo que tenías en el editor…")
        show(Screen.INICIO)
        lifecycleScope.launch {
            try {
                if (sticker) stillLabel = when (withContext(Dispatchers.IO) { StickerMaker.kindOf(v) }) {
                    StickerMaker.Kind.GIF -> "GIF animado"
                    StickerMaker.Kind.ANIMATED_WEBP -> "Sticker animado"
                    else -> "Foto o sticker"
                }
                setVisual(v, if (sticker) Kind.STILL else Kind.VIDEO)
                videoStartMs = i.getLongExtra(X_VSTART, 0)
                player?.seekTo(videoStartMs)
                stickerMs = i.getLongExtra(X_LENGTH, StickerMaker.MAX_MS).coerceIn(500, StickerMaker.MAX_MS)
                val ownSound = i.getBooleanExtra(X_OWN_SOUND, false)
                val other = i.getStringExtra(X_SOUND)?.let { File(it) }?.takeIf { it.exists() }
                if (!ownSound && other != null) {
                    tracks.removeAll { it.followsVideo } // usabas otro sonido: el del video no va
                    val t = newTrack(other, "sonido elegido")
                    t.cutStartMs = i.getLongExtra(X_SOUND_START, 0)
                    t.loop = i.getBooleanExtra(X_REPEAT, false)
                    t.lengthMs = min(stickerMs, max(100, t.availableMs))
                    tracks.add(t)
                }
                say("Listo. Tenés ${tracksText()}.")
            } catch (e: Exception) {
                say(e.message ?: "No pude abrir lo del editor.")
            }
            show(Screen.INICIO, announce = statusText)
        }
    }

    private fun loadVisual(uri: Uri) {
        stopAll()
        say("Abriendo…")
        lifecycleScope.launch {
            try {
                val f = withContext(Dispatchers.IO) { copyToCache(uri, "imagen") }
                val k = withContext(Dispatchers.IO) { StickerMaker.kindOf(f) }
                stillLabel = when (k) {
                    StickerMaker.Kind.GIF -> "GIF animado"
                    StickerMaker.Kind.ANIMATED_WEBP -> "Sticker animado"
                    else -> "Foto"
                }
                setVisual(f, if (k == StickerMaker.Kind.VIDEO) Kind.VIDEO else Kind.STILL)
                say(if (kind == Kind.VIDEO) "Video de ${Conversation.fmt(videoMs)} cargado." +
                        (if (videoHasSound) " Su sonido quedó como una pista." else " No tiene sonido: agregá uno.")
                    else "$stillLabel cargado. Ahora agregá un sonido.")
            } catch (e: Exception) {
                say(e.message ?: "No pude abrir esa imagen o video.")
            }
            show(Screen.INICIO, announce = statusText)
        }
    }

    /** Cambia la imagen. Si es un video con sonido, su sonido pasa a ser una pista (pegada a la imagen). */
    private suspend fun setVisual(f: File, k: Kind) {
        val ms = if (k == Kind.VIDEO) withContext(Dispatchers.IO) { StickerMaker.videoDurationMs(f) } else 0
        if (k == Kind.VIDEO && ms <= 0) throw StickerException("No pude leer ese video.")
        tracks.removeAll { it.followsVideo }
        visual = f; kind = k; videoMs = ms; videoStartMs = 0
        player?.release(); player = null
        if (k == Kind.VIDEO) {
            player = ExoPlayer.Builder(this).build().apply {
                setMediaItem(MediaItem.fromUri(Uri.fromFile(f))); volume = 0f; prepare()
            }
            if (tracks.isEmpty()) stickerMs = min(StickerMaker.MAX_MS, ms).coerceAtLeast(500)
        }
        videoHasSound = k == Kind.VIDEO && withContext(Dispatchers.IO) { Audio.hasAudio(f) }
        if (videoHasSound) tracks.add(0, videoTrack(f))
    }

    private suspend fun videoTrack(f: File): Track {
        val t = Track("Sonido del video", f, withContext(Dispatchers.IO) { Audio.durationMs(f) }, followsVideo = true)
        t.pcm = withContext(Dispatchers.IO) { Audio.decode(f, 0, Mixer.MAX_SOURCE_MS) }
        return t
    }

    private suspend fun newTrack(f: File, name: String): Track {
        if (!withContext(Dispatchers.IO) { Audio.hasAudio(f) }) throw StickerException("Ese archivo no tiene sonido.")
        val ms = withContext(Dispatchers.IO) { Audio.durationMs(f) }
        val pcm = withContext(Dispatchers.IO) { Audio.decode(f, 0, Mixer.MAX_SOURCE_MS) }
        val real = pcm.durationMs
        return Track(name, f, if (real in 1 until ms) real else ms).also { it.pcm = pcm }
    }

    private fun addSoundFile(uri: Uri) {
        stopAll()
        say("Preparando el sonido…")
        val name = displayName(uri) ?: "sin nombre"
        lifecycleScope.launch {
            try {
                val f = withContext(Dispatchers.IO) { copyToCache(uri, "sonido") }
                val t = newTrack(f, name)
                tracks.add(t)
                say("Agregado. Dura ${Conversation.fmt(t.sourceMs)} y empieza al principio del sticker.")
                current = t; show(Screen.PISTA, announce = "${trackTitle(t)} agregado")
            } catch (e: Exception) {
                say(e.message ?: "No pude abrir ese sonido.")
            }
        }
    }

    private fun displayName(uri: Uri): String? = try {
        contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.substringBeforeLast('.') else null
        }
    } catch (e: Exception) { null }

    private fun tracksText(): String = when (tracks.size) {
        0 -> "ningún sonido"
        1 -> "un sonido"
        else -> "${tracks.size} sonidos"
    }

    // ---------- Grabar con el micrófono ----------

    private val REC_TEXT = "🎙️ Grabar con el micrófono"
    private val STOP_REC_TEXT = "⏹️ Parar la grabación"
    private var recorder: MediaRecorder? = null
    private var recordFile: File? = null
    private var recordStartedAt = 0L
    private var recordButton: MaterialButton? = null

    private fun toggleRecording() {
        if (recorder != null) { stopRecording(); return }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startRecording()
        else askMic.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun startRecording() {
        stopAll()
        val f = File(work, "grabacion-${System.nanoTime()}.m4a")
        try {
            @Suppress("DEPRECATION")
            val base = if (android.os.Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()
            val r = base.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioSamplingRate(48000)
                setAudioEncodingBitRate(96_000)
                setOutputFile(f.path)
                prepare(); start()
            }
            recorder = r; recordFile = f; recordStartedAt = System.currentTimeMillis()
            recordButton?.text = STOP_REC_TEXT
            say("Grabando.")
            handler.postDelayed({ if (recorder != null) stopRecording() }, 30_000)
        } catch (e: Exception) {
            recorder = null
            say("No pude usar el micrófono.")
        }
    }

    private fun stopRecording() {
        val r = recorder ?: return
        recorder = null
        val ok = try { r.stop(); true } catch (e: Exception) { false } finally { r.release() }
        recordButton?.text = REC_TEXT
        val f = recordFile
        if (!ok || f == null || System.currentTimeMillis() - recordStartedAt < 400) { say("La grabación fue muy corta."); return }
        lifecycleScope.launch {
            try {
                val n = tracks.count { it.name.startsWith("grabación") } + 1
                val t = newTrack(f, "grabación $n")
                tracks.add(t)
                say("Grabación de ${Conversation.fmt(t.sourceMs)} agregada.")
                current = t; show(Screen.PISTA, announce = "${trackTitle(t)} agregada")
            } catch (e: Exception) {
                say(e.message ?: "No pude usar la grabación.")
            }
        }
    }

    // ---------- Reproducir ----------

    private val PLAY_TEXT = "▶ Escuchar cómo queda"
    private val SOLO_TEXT = "▶ Escuchar solo este sonido"
    private val STOP_TEXT = "⏸ Parar"
    private val MARK_TEXT = "👂 Elegir de oído cuándo empieza"
    private val EAR_TEXT = "👂 Buscar de oído la parte del audio"
    private val VIDEO_EAR_TEXT = "👂 Elegir de oído desde dónde empieza"
    private val MARK_NOW = "Tocá ahora para que empiece acá"

    private enum class Mode { NONE, PLAY, SOLO, MARK, EAR, VIDEO_EAR }
    private var mode = Mode.NONE
    private var playFrom = 0L
    private var playStartedAt = 0L
    private var markTarget: Track? = null

    private fun mixFor(solo: Track? = null, without: Track? = null): Pcm =
        Mixer.mix(tracks.filter { it !== without }, stickerMs, videoStartMs, max(videoMs, 1), solo)

    private val tick = object : Runnable {
        override fun run() {
            if (mode != Mode.PLAY && mode != Mode.MARK && mode != Mode.SOLO) return
            val pos = playFrom + System.currentTimeMillis() - playStartedAt
            if (pos >= stickerMs) {
                if (mode == Mode.MARK) say("Terminó sin que toques. Probá de nuevo.")
                stopAll(); return
            }
            timeline?.playhead = pos
            // Video más corto que el sticker: vuelve a empezar, como en el sticker.
            player?.let { p ->
                val span = min(stickerMs, videoMs - videoStartMs)
                if (p.currentPosition >= videoStartMs + span || p.playbackState == Player.STATE_ENDED) { p.seekTo(videoStartMs); p.play() }
            }
            handler.postDelayed(this, 40)
        }
    }

    private fun togglePlay() {
        if (mode != Mode.NONE) { stopAll(); return }
        if (visual == null && tracks.isEmpty()) { say("Primero elegí la imagen o agregá un sonido."); return }
        play(solo = null, from = 0)
        if (mode == Mode.PLAY) playButton?.text = STOP_TEXT
    }

    private fun toggleSolo(t: Track) {
        if (mode != Mode.NONE) { stopAll(); return }
        play(solo = t, from = if (t.followsVideo) 0 else min(t.atMs, max(0, stickerMs - 100)), m = Mode.SOLO)
        if (mode == Mode.SOLO) soloButton?.text = STOP_TEXT
    }

    private fun play(solo: Track?, from: Long, without: Track? = null, m: Mode = Mode.PLAY) {
        stopAll()
        val pcm = mixFor(solo, without)
        val startSample = (from * Pcm.RATE / 1000).toInt().coerceIn(0, pcm.samples.size)
        val n = pcm.samples.size - startSample
        if (n <= 0) return
        audio = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(Pcm.RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(n * 2)
            .build().also { it.write(pcm.samples, startSample, n) }
        player?.let { p ->
            val span = max(1, min(stickerMs, videoMs - videoStartMs))
            p.volume = 0f; p.seekTo(videoStartMs + from % span); p.play()
        }
        if (player != null) poster?.visibility = View.GONE
        (stickerView?.drawable as? AnimatedImageDrawable)?.start()
        audio?.play()
        mode = m; playFrom = from; playStartedAt = System.currentTimeMillis()
        handler.removeCallbacks(tick); handler.post(tick)
    }

    /** Suena todo lo demás desde el principio; al tocar de nuevo, el sonido empieza en ese momento. */
    private fun markEntry(t: Track, done: () -> Unit) {
        if (mode == Mode.MARK && markTarget === t) {
            val pos = playFrom + System.currentTimeMillis() - playStartedAt
            stopAll()
            t.atMs = (Math.round(pos / 100.0) * 100).coerceIn(0, max(0, stickerMs - 100))
            done()
            say("Listo: empieza en ${Conversation.fmt(t.atMs)}.")
            return
        }
        markTarget = t
        play(solo = null, from = 0, without = t, m = Mode.MARK)
        if (mode == Mode.MARK) markButton?.text = MARK_NOW
    }

    /** Reproduce el archivo desde donde está el corte; al tocar de nuevo, el corte queda ahí. */
    private fun findCutByEar(t: Track, done: () -> Unit) {
        if (mode == Mode.EAR) {
            val pos = earPlayer?.currentPosition ?: t.cutStartMs
            stopAll()
            t.cutStartMs = (Math.round(pos / 100.0) * 100).coerceIn(0, max(0, t.sourceMs - 100))
            done()
            say("Listo: toma el audio desde ${Conversation.fmt(t.cutStartMs)}.")
            return
        }
        stopAll()
        val p = earPlayer ?: ExoPlayer.Builder(this).build().also { earPlayer = it }
        p.setMediaItem(MediaItem.fromUri(Uri.fromFile(t.file))); p.prepare(); p.seekTo(t.cutStartMs); p.volume = 1f; p.play()
        mode = Mode.EAR
        earButton?.text = MARK_NOW
    }

    /** Reproduce el video con su sonido; al tocar de nuevo, el sticker empieza ahí. */
    private fun videoStartByEar(done: () -> Unit) {
        val p = player ?: return
        if (mode == Mode.VIDEO_EAR) {
            val pos = p.currentPosition
            stopAll()
            videoStartMs = (Math.round(pos / 100.0) * 100).coerceIn(0, max(0, videoMs - 500))
            p.seekTo(videoStartMs)
            done()
            say("Listo: el video empieza en ${Conversation.fmt(videoStartMs)}.")
            return
        }
        stopAll()
        p.volume = 1f; p.seekTo(videoStartMs); p.play()
        poster?.visibility = View.GONE
        mode = Mode.VIDEO_EAR
        videoEarButton?.text = MARK_NOW
    }

    private fun stopAll() {
        mode = Mode.NONE
        handler.removeCallbacks(tick)
        audio?.let { try { it.stop() } catch (_: Exception) {}; it.release() }
        audio = null
        earPlayer?.pause()
        player?.let { it.pause(); it.volume = 0f; it.seekTo(videoStartMs) }
        (stickerView?.drawable as? AnimatedImageDrawable)?.stop()
        poster?.visibility = View.VISIBLE
        timeline?.playhead = -1
        playButton?.text = PLAY_TEXT
        soloButton?.text = SOLO_TEXT
        markButton?.text = MARK_TEXT
        earButton?.text = EAR_TEXT
        videoEarButton?.text = VIDEO_EAR_TEXT
    }

    // ---------- Enviar ----------

    private var sendButton: MaterialButton? = null
    private var sendProgress: LinearProgressIndicator? = null
    private var sendStatus: TextView? = null
    private var sending = false
    private val SEND_TEXT = "Mandar a mi chat de WhatsApp"

    private fun showProgress(msg: String, percent: Int?) {
        sendStatus?.text = msg
        sendProgress?.let { bar ->
            bar.visibility = View.VISIBLE
            if (percent == null) bar.isIndeterminate = true
            else { if (bar.isIndeterminate) bar.isIndeterminate = false; bar.setProgressCompat(percent, true) }
        }
    }

    private fun percentFor(msg: String): Int? {
        Regex("cuadro (\\d+) de (\\d+)").find(msg)?.let { m ->
            val (i, n) = m.destructured
            return 15 + 45 * i.toInt() / maxOf(1, n.toInt())
        }
        Regex("intento (\\d+)").find(msg)?.let { return minOf(80, 60 + 4 * it.groupValues[1].toInt()) }
        return when {
            msg.startsWith("Preparando la imagen") -> 12
            msg.startsWith("Achicando") -> 40
            msg.startsWith("Preparando el audio") -> 82
            else -> null
        }
    }

    private fun send() {
        if (sending) return
        val v = visual ?: run { sendStatus?.text = "Primero elegí la imagen: tocá la tarjeta «Imagen»."; return }
        if (tracks.isEmpty()) { sendStatus?.text = "Agregá al menos un sonido."; return }
        val testBuild = applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        if (!BotEngine.isLinked && !testBuild) { sendStatus?.text = "Primero vinculá tu WhatsApp en la pantalla principal."; return }
        stopAll()
        sending = true; sendButton?.isEnabled = false; sendButton?.text = "Mandando…"
        showProgress("Mezclando los sonidos…", 5)
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val progress: (String) -> Unit = { msg -> runOnUiThread { showProgress(msg, percentFor(msg)) } }
                    val st = StickerMaker.makeWithPcm(v, mixFor(), work, videoStartMs, progress = progress)
                    runOnUiThread { showProgress("Mandando a WhatsApp…", 90) }
                    BotEngine.sendSticker(st)
                }
                showProgress("Listo. El sticker está en tu chat contigo mismo de WhatsApp.", 100)
            } catch (e: Exception) {
                sendProgress?.visibility = View.GONE
                val msg = e.message ?: "No pude mandar el sticker."
                sendStatus?.text = if (msg.contains("de nuevo")) msg else "$msg Podés probar de nuevo."
            } finally {
                sending = false; sendButton?.isEnabled = true; sendButton?.text = SEND_TEXT
            }
        }
    }

    // ---------- Línea de tiempo (solo para ver; TalkBack usa los textos) ----------

    private inner class TimelineView(ctx: Context) : View(ctx) {
        var playhead = -1L
            set(v) { field = v; invalidate() }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rowH = ctx.dp(18).toFloat()
        private val gap = ctx.dp(5).toFloat()
        private val colors = intArrayOf(Palette.AZUL, Palette.NARANJA, Palette.VERDE, Palette.ROSA, Palette.TURQUESA, Palette.AMBAR)

        init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

        fun refresh() { requestLayout(); invalidate() }

        override fun onMeasure(w: Int, h: Int) {
            val rows = 1 + tracks.size
            setMeasuredDimension(MeasureSpec.getSize(w), (rows * (rowH + gap) + gap).toInt())
        }

        override fun onDraw(c: Canvas) {
            val w = width.toFloat()
            val total = stickerMs.toFloat().coerceAtLeast(1f)
            fun x(ms: Long) = ms / total * w
            paint.color = context.themeColor(M.attr.colorSurfaceContainerHighest)
            c.drawRoundRect(RectF(0f, 0f, w, height.toFloat()), 12f, 12f, paint)
            var y = gap
            paint.color = Palette.VIOLETA
            if (visual != null) c.drawRoundRect(RectF(0f, y, w, y + rowH), 8f, 8f, paint)
            y += rowH + gap
            tracks.forEachIndexed { i, t ->
                paint.color = colors[i % colors.size]
                paint.alpha = if (t.volume == 0) 70 else 255
                val start = if (t.followsVideo) 0 else t.atMs
                val end = if (t.followsVideo) stickerMs else t.endMs(stickerMs)
                if (end > start) c.drawRoundRect(RectF(x(start), y, x(end), y + rowH), 8f, 8f, paint)
                paint.alpha = 255
                y += rowH + gap
            }
            if (playhead >= 0) {
                paint.color = Palette.ROJO
                c.drawRect(x(playhead) - 2, 0f, x(playhead) + 2, height.toFloat(), paint)
            }
        }
    }
}
