package com.stickerbot.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaRecorder
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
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
import androidx.media3.exoplayer.ExoPlayer
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.min
import com.google.android.material.R as M

/**
 * Editor de pistas: varias imágenes seguidas (videos, GIF, stickers o fotos) y varios sonidos que suenan juntos.
 *
 * Pantallas cortas, una por cosa:
 * - Inicio: escuchar, duración, una tarjeta por imagen y por sonido, agregar y mandar.
 * - Una imagen: desde dónde (videos), cuánto dura, orden, cambiar o quitar.
 * - Un sonido: ¿cuándo empieza?, ¿qué parte?, ¿cuánto suena?, volumen; primero de oído.
 * - Agregar un sonido: archivo, micrófono o el sonido de un video.
 */
class TracksActivity : AppCompatActivity() {
    companion object {
        const val MAX_TRACKS = 8
        const val MAX_CLIPS = 10
        private const val MIN_CLIP = 500L
        private const val PREVIEW_SIZE = 256
        /** Foto sola: cuánto dura si no se dice otra cosa. */
        private const val STILL_MS = 5000L

        /** Extra del intent: abrir el proceso actual del bot (con todo lo que se mandó en el chat). */
        const val EXTRA_PROCESO = "proceso"
        /** Extra del intent: descripción del sticker escrita en el editor simple. */
        const val EXTRA_DESCRIPCION = "descripcion"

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

    private enum class Screen { INICIO, SONIDO, IMAGEN, AGREGAR, TEXTO, DESCRIPCION }

    private val work by lazy { File(cacheDir, "pistas").apply { mkdirs() } }
    private val clips = mutableListOf<Clip>()
    private val tracks = mutableListOf<Track>()
    private var fromProcess = false
    private var stickerText: StickerText? = null  // texto propio encima de la imagen
    private var textOverlay: ImageView? = null
    private var description = ""  // descripción del sticker (la lee TalkBack en WhatsApp)

    /** El sticker dura lo que suman las imágenes (1 minuto como máximo). */
    private val stickerMs: Long get() = if (clips.isEmpty()) StickerMaker.MAX_MS else VisualSequence.totalMs(clips).coerceIn(MIN_CLIP, StickerMaker.MAX_MS)

    private var screen = Screen.INICIO
    private var currentTrack: Track? = null
    private var currentClip: Clip? = null
    private var replaceClip: Clip? = null // al elegir una imagen: reemplaza esta (o agrega una nueva si es null)

    private lateinit var scroll: ScrollView
    private lateinit var page: LinearLayout
    private var status: TextView? = null
    private var statusText = ""
    private var timeline: TimelineView? = null
    private var previewView: ImageView? = null
    private var playButton: MaterialButton? = null
    private var soloButton: MaterialButton? = null
    private var markButton: MaterialButton? = null
    private var earButton: MaterialButton? = null
    private var videoEarButton: MaterialButton? = null
    private val homeCards = LinkedHashMap<Any, MaterialCardView>()

    private var previewFrames: List<Bitmap>? = null
    private var previewJob: Job? = null
    private var earPlayer: ExoPlayer? = null   // un archivo entero, para elegir de oído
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
        stickerText = StickerText.from(intent)
        description = intent?.getStringExtra(EXTRA_DESCRIPCION) ?: ""
        page = column()
        scroll = ScrollView(this).apply { addView(page); isFillViewport = true }
        withToolbar(scroll, back = true)
        supportActionBar?.setDisplayShowTitleEnabled(false)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { goBack() }
        })
        when {
            intent?.getBooleanExtra(EXTRA_PROCESO, false) == true -> loadProcess()
            intent?.hasExtra(X_VISUAL) == true -> loadFromSimpleEditor()
            else -> show(Screen.INICIO)
        }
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
        earPlayer?.release(); audio?.release()
        super.onDestroy()
    }

    /** Mensaje de estado (TalkBack lo lee). Aparece en la pantalla siguiente una sola vez. */
    private fun say(msg: String) {
        statusText = msg
        status?.text = msg
    }

    // ---------- Nombres y resúmenes ----------

    private fun clipTitle(c: Clip) = "Imagen ${clips.indexOf(c) + 1}: ${c.label}"

    private fun clipSummary(c: Clip): String {
        val i = clips.indexOf(c)
        val at = VisualSequence.starts(clips).getOrElse(i) { 0 }
        val parts = ArrayList<String>()
        parts += if (clips.size == 1) "Dura ${Conversation.fmt(c.lengthMs)}"
                 else "Se ve desde ${Conversation.fmt(at)} hasta ${Conversation.fmt(at + c.lengthMs)}"
        if (c.type == Clip.Type.VIDEO) parts += "toma el video desde ${Conversation.fmt(c.startMs)}"
        if (c.type != Clip.Type.STILL && c.loopSpanMs < c.lengthMs) parts += "se repite"
        return parts.joinToString(", ") + "."
    }

    private fun trackTitle(t: Track): String {
        val c = t.clip
        return when {
            c != null && clips.size == 1 -> "Sonido del video"
            c != null -> "Sonido de la imagen ${clips.indexOf(c) + 1}"
            else -> "Sonido ${tracks.indexOf(t) + 1}: ${t.name}"
        }
    }

    private fun volumeText(t: Track) = if (t.volume == 0) "muda" else "volumen ${t.volume} %"

    private fun summary(t: Track): String {
        t.clip?.let { c ->
            return if (clips.size == 1) "Suena junto con la imagen, ${volumeText(t)}."
                   else "Suena mientras se ve la imagen ${clips.indexOf(c) + 1}, ${volumeText(t)}."
        }
        if (t.atMs >= stickerMs) return "Empieza después de que termina el sticker: no se escucha."
        val end = t.endMs(stickerMs)
        return "Empieza en ${Conversation.fmt(t.atMs)} y termina en ${Conversation.fmt(end)}" +
            (if (t.loop) ", repitiéndose" else "") + ", ${volumeText(t)}."
    }

    private fun tracksText() = when (tracks.size) { 0 -> "ningún sonido"; 1 -> "un sonido"; else -> "${tracks.size} sonidos" }
    private fun clipsText() = when (clips.size) { 0 -> "ninguna imagen"; 1 -> "una imagen"; else -> "${clips.size} imágenes" }

    // ---------- Imágenes: orden y duraciones ----------

    /** Si se pasan de 1 minuto, achica las otras imágenes (las más largas primero), y si no alcanza, esta. */
    private fun fitTotal(keep: Clip?) {
        while (VisualSequence.totalMs(clips) > StickerMaker.MAX_MS) {
            val over = VisualSequence.totalMs(clips) - StickerMaker.MAX_MS
            val victim = clips.filter { it !== keep && it.lengthMs > MIN_CLIP }.maxByOrNull { it.lengthMs }
                ?: keep?.takeIf { it.lengthMs > MIN_CLIP } ?: break
            victim.lengthMs = max(MIN_CLIP, victim.lengthMs - max(100, min(over, victim.lengthMs - MIN_CLIP)))
        }
    }

    private fun defaultLength(c: Clip, others: Long): Long {
        val natural = when (c.type) {
            Clip.Type.VIDEO -> c.sourceMs
            Clip.Type.GIF, Clip.Type.ANIMATED_WEBP -> max(1000, c.sourceMs)
            Clip.Type.STILL -> if (others > 0) 2000 else STILL_MS
        }
        val room = StickerMaker.MAX_MS - others
        return (min(natural, max(MIN_CLIP, room)) / 100 * 100).coerceIn(MIN_CLIP, StickerMaker.MAX_MS)
    }

    private fun linkedTrack(c: Clip): Track? = tracks.firstOrNull { it.clip === c }

    private suspend fun addClip(f: File, replace: Clip? = null, withSound: Boolean = true): Clip {
        val c = withContext(Dispatchers.IO) { Clip.from(f) }
        if (replace != null && replace in clips) {
            val i = clips.indexOf(replace)
            c.lengthMs = replace.lengthMs.coerceAtMost(if (c.type == Clip.Type.VIDEO) max(MIN_CLIP, c.sourceMs) else StickerMaker.MAX_MS)
            clips[i] = c
            linkedTrack(replace)?.let { tracks.remove(it) }
        } else {
            if (clips.size >= MAX_CLIPS) throw StickerException("Ya hay $MAX_CLIPS imágenes, que es el máximo.")
            c.lengthMs = defaultLength(c, VisualSequence.totalMs(clips))
            clips.add(c)
        }
        fitTotal(keep = c)
        if (withSound && c.hasSound) tracks.add(clipTrack(c))
        return c
    }

    private suspend fun clipTrack(c: Clip): Track {
        val t = Track("Sonido del video", c.file, withContext(Dispatchers.IO) { Audio.durationMs(c.file) }, followsVideo = true)
        t.clip = c
        t.pcm = withContext(Dispatchers.IO) { Audio.decode(c.file, 0, Mixer.MAX_SOURCE_MS) }
        return t
    }

    private fun removeClip(c: Clip) {
        clips.remove(c)
        linkedTrack(c)?.let { tracks.remove(it) }
    }

    // ---------- Pantallas ----------

    private fun show(s: Screen, announce: String? = null) {
        stopAll()
        screen = s
        page.removeAllViews()
        status = null; timeline = null; previewView = null; textOverlay = null; playButton = null; soloButton = null
        markButton = null; earButton = null; videoEarButton = null; recordButton = null
        sendButton = null; sendProgress = null; sendStatus = null
        homeCards.clear()
        when (s) {
            Screen.INICIO -> home()
            Screen.SONIDO -> currentTrack?.takeIf { it in tracks }?.let { trackScreen(it) } ?: run { screen = Screen.INICIO; home() }
            Screen.IMAGEN -> currentClip?.takeIf { it in clips }?.let { clipScreen(it) } ?: run { screen = Screen.INICIO; home() }
            Screen.AGREGAR -> addScreen()
            Screen.TEXTO -> textScreen()
            Screen.DESCRIPCION -> descriptionScreen()
        }
        scroll.scrollTo(0, 0)
        announce?.let { page.announceForAccessibility(it) }
    }

    private fun addStatus() {
        status = page.live(statusText)
        statusText = ""
    }

    /** Pantalla principal. */
    private fun home() {
        page.title("Editor de pistas")
        addStatus()
        if (clips.isNotEmpty()) {
            previewView = ImageView(this).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                setBackgroundColor(0xFF000000.toInt())
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                previewFrames?.firstOrNull()?.let { setImageBitmap(it) }
            }
            // El texto propio va encima, en el mismo cuadrado que la imagen.
            val box = android.widget.FrameLayout(this)
            box.addView(previewView, android.widget.FrameLayout.LayoutParams(MATCH, MATCH))
            textOverlay = ImageView(this).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            box.addView(textOverlay, android.widget.FrameLayout.LayoutParams(MATCH, MATCH))
            page.addView(box, LinearLayout.LayoutParams(MATCH, dp(220)).apply { topMargin = dp(12) })
            refreshTextOverlay()
            timeline = TimelineView(this).also { page.addView(it, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) }) }
            if (previewFrames == null) renderPreview()
        }
        playButton = page.primary(PLAY_TEXT) { togglePlay() }

        when {
            clips.size == 1 -> {
                val c = clips[0]
                Stepper(page, "El sticker dura", "Medio segundo menos", "Medio segundo más", { Conversation.fmt(it) },
                    c.lengthMs, MIN_CLIP, StickerMaker.MAX_MS, 500, bigStep = 5000) { v -> c.lengthMs = v; changedClips() }
            }
            clips.size > 1 -> page.body("El sticker dura ${Conversation.fmt(stickerMs)}: la suma de las imágenes.")
        }

        page.subtitle("Imágenes")
        page.body(if (clips.size > 1) "Se ven una detrás de otra. Tocá una para cambiar su orden o su duración." else "Tocá la imagen para ajustarla.", muted = true)
        val violet = intArrayOf(Palette.VIOLETA, 0xFF4A2C8A.toInt())
        clips.forEachIndexed { i, c ->
            homeCards[c] = page.colorCard("🖼️", clipTitle(c), clipSummary(c), violet[i % 2]) {
                currentClip = c; show(Screen.IMAGEN, announce = clipTitle(c))
            }
        }
        if (clips.size < MAX_CLIPS) page.colorCard("➕", if (clips.isEmpty()) "Elegir la imagen" else "Agregar otra imagen",
            "Un video, un GIF o una foto.", Palette.GRIS) {
            replaceClip = null
            pickVisual.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
        }

        page.subtitle("Sonidos")
        page.body("Suenan todos juntos. Tocá uno para elegir cuándo empieza, qué parte y el volumen.", muted = true)
        val colors = intArrayOf(Palette.AZUL, Palette.NARANJA, Palette.VERDE, Palette.ROSA, Palette.TURQUESA, Palette.AMBAR)
        tracks.forEachIndexed { i, t ->
            homeCards[t] = page.colorCard(if (t.clip != null) "🎬" else "🎵", trackTitle(t), summary(t), colors[i % colors.size]) {
                currentTrack = t; show(Screen.SONIDO, announce = trackTitle(t))
            }
        }
        if (tracks.size < MAX_TRACKS) page.colorCard("➕", "Agregar un sonido", "Un audio, un video o una grabación.", Palette.GRIS) {
            show(Screen.AGREGAR, announce = "Agregar un sonido")
        }

        page.subtitle("Texto")
        val t = stickerText?.takeUnless { it.isEmpty }
        page.colorCard("✏️", if (t == null) "Agregar un texto" else "Texto: ${t.text.trim()}",
            if (t == null) "Se ve encima de la imagen durante todo el sticker." else t.describe().substringAfter("», "),
            Palette.CABECERA_1) { show(Screen.TEXTO, announce = "Texto del sticker") }

        page.subtitle("Descripción")
        val d = description.trim()
        page.colorCard("📝", if (d.isEmpty()) "Agregar una descripción" else "Descripción: $d",
            "Aparece en la ventana que se abre al tocar el sticker. No se ve en la imagen.",
            Palette.TURQUESA) { show(Screen.DESCRIPCION, announce = "Descripción del sticker") }

        page.space(8)
        sendButton = page.primary(if (sending) "Mandando…" else SEND_TEXT) { send() }.apply { isEnabled = !sending }
        sendProgress = LinearProgressIndicator(this).apply {
            max = 100; trackCornerRadius = dp(4); trackThickness = dp(8); visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        page.addView(sendProgress, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(12) })
        sendStatus = page.live()
    }

    /** Pantalla del texto propio. */
    private fun textScreen() {
        page.title("Texto del sticker")
        page.body("Escribí lo que quieras que se lea en el sticker y elegí dónde va, el tamaño y el color.", muted = true)
        val box = android.widget.FrameLayout(this).apply { setBackgroundColor(0xFF000000.toInt()) }
        previewView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_XY
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            previewFrames?.firstOrNull()?.let { setImageBitmap(it) }
        }
        box.addView(previewView, android.widget.FrameLayout.LayoutParams(MATCH, MATCH))
        textOverlay = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_XY
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        box.addView(textOverlay, android.widget.FrameLayout.LayoutParams(MATCH, MATCH))
        page.addView(box, LinearLayout.LayoutParams(dp(220), dp(220)).apply { topMargin = dp(12); gravity = android.view.Gravity.CENTER_HORIZONTAL })
        refreshTextOverlay()
        page.textControls(stickerText) { t -> stickerText = t; refreshTextOverlay() }
        if (stickerText?.isEmpty == false) page.secondary("Sacar el texto") {
            stickerText = null; say("Texto sacado."); show(Screen.INICIO, announce = statusText)
        }
        page.primary("Listo") {
            say(if (stickerText?.isEmpty == false) "Texto puesto: ${stickerText!!.describe()}." else "Sin texto.")
            show(Screen.INICIO, announce = statusText)
        }
    }

    /** Pantalla de la descripción del sticker. */
    private fun descriptionScreen() {
        page.title("Descripción del sticker")
        page.body("Escribí lo que quieras que aparezca en la ventana que se abre al tocar el sticker en WhatsApp. TalkBack también la lee.", muted = true)
        page.descriptionField(description) { description = it }
        page.authorField()
        if (description.isNotBlank()) page.secondary("Sacar la descripción") {
            description = ""; say("Descripción sacada."); show(Screen.INICIO, announce = statusText)
        }
        page.primary("Listo") {
            say(if (description.isNotBlank()) "Descripción puesta: ${description.trim()}." else "Sin descripción.")
            show(Screen.INICIO, announce = statusText)
        }
    }

    private var overlayJob: Job? = null

    /** Redibuja el texto encima de la vista previa (un poco después de escribir, para no hacerlo en cada letra). */
    private fun refreshTextOverlay() {
        overlayJob?.cancel()
        val t = stickerText
        if (t == null || t.isEmpty) { textOverlay?.setImageDrawable(null); return }
        overlayJob = lifecycleScope.launch {
            delay(150)
            val bmp = withContext(Dispatchers.Default) { t.layer(StickerMaker.SIZE) }
            textOverlay?.setImageBitmap(bmp)
        }
    }

    /** Algo cambió en las imágenes: textos, línea de tiempo y vista previa. */
    private fun changedClips() {
        for ((k, card) in homeCards) {
            val (title, detail) = when (k) { is Clip -> clipTitle(k) to clipSummary(k); is Track -> trackTitle(k) to summary(k); else -> continue }
            card.contentDescription = "$title. $detail"
            ((card.getChildAt(0) as? LinearLayout)?.getChildAt(1) as? LinearLayout)?.let { texts ->
                (texts.getChildAt(1) as? TextView)?.text = detail
            }
        }
        timeline?.refresh()
        renderPreview()
    }

    /** Pantalla de una imagen. */
    private fun clipScreen(c: Clip) {
        page.title(clipTitle(c))
        val sum = page.live(clipSummary(c))
        addStatus()
        val changed = { sum.text = clipSummary(c); renderPreview() }

        if (c.type == Clip.Type.VIDEO && c.sourceMs > 600) {
            page.subtitle("¿Desde dónde del video?")
            page.body("El video dura ${Conversation.fmt(c.sourceMs)}. Tocá el botón de oído: suena el video y tocás el mismo botón cuando llegue la parte que querés.", muted = true)
            lateinit var st: Stepper
            videoEarButton = page.primary(VIDEO_EAR_TEXT) { clipStartByEar(c) { st.value = c.startMs; st.refresh(); changed() } }
            st = Stepper(page, "Toma el video desde", "Medio segundo antes", "Medio segundo después", { Conversation.fmt(it) },
                c.startMs, 0, max(0, c.sourceMs - MIN_CLIP), 500, bigStep = 5000) { v -> c.startMs = v; changed() }
        }

        page.subtitle("¿Cuánto dura?")
        val others = VisualSequence.totalMs(clips) - c.lengthMs
        if (c.type != Clip.Type.STILL) page.body("Si dura más que ${if (c.type == Clip.Type.VIDEO) "lo que queda del video" else "la animación"}, se repite.", muted = true)
        Stepper(page, "Dura", "Medio segundo menos", "Medio segundo más", { Conversation.fmt(it) },
            c.lengthMs, MIN_CLIP, max(MIN_CLIP, StickerMaker.MAX_MS - others), 500, bigStep = 5000) { v -> c.lengthMs = v; changed() }
        if (clips.size > 1) page.body("Las imágenes suman como máximo 1 minuto. Para que esta dure más, achicá otra.", muted = true)

        if (clips.size > 1) {
            page.subtitle("Orden")
            val i = clips.indexOf(c)
            if (i > 0) page.secondary("⬆️ Pasar antes (que sea la imagen $i)") { moveClip(c, -1) }
            if (i < clips.size - 1) page.secondary("⬇️ Pasar después (que sea la imagen ${i + 2})") { moveClip(c, +1) }
        }

        page.space(8)
        page.secondary("Cambiar por otro video, GIF o foto") {
            replaceClip = c
            pickVisual.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
        }
        page.secondary("🗑️ Quitar esta imagen") {
            confirm("¿Quitar «${clipTitle(c)}»?", "Quitar") {
                removeClip(c); previewFrames = null
                say("Imagen quitada. Quedan ${clipsText()}.")
                show(Screen.INICIO, announce = "Imagen quitada")
            }
        }
        page.primary("✓ Listo, volver") { show(Screen.INICIO, announce = "Editor de pistas") }
    }

    private fun moveClip(c: Clip, d: Int) {
        val i = clips.indexOf(c); val j = i + d
        if (j !in clips.indices) return
        clips.removeAt(i); clips.add(j, c)
        previewFrames = null
        say("Listo, ahora es la imagen ${j + 1}.")
        show(Screen.IMAGEN, announce = "Ahora es la imagen ${j + 1}")
    }

    /** Pantalla de un sonido. */
    private fun trackScreen(t: Track) {
        page.title(trackTitle(t))
        val sum = page.live(summary(t))
        addStatus()
        val changed = { sum.text = summary(t) }
        soloButton = page.secondary(SOLO_TEXT) { toggleSolo(t) }

        if (t.clip != null) {
            page.body("Este sonido va siempre junto con su imagen: se mueve y se corta con ella. Podés cambiarle el volumen o quitarlo.")
        } else {
            page.subtitle("¿Cuándo empieza a sonar?")
            page.body("Tocá el botón de oído: suena el sticker sin este sonido. Cuando llegue el momento, tocá el mismo botón otra vez.", muted = true)
            lateinit var atStepper: Stepper
            markButton = page.primary(MARK_TEXT) { markEntry(t) { atStepper.value = t.atMs; atStepper.refresh(); changed() } }
            atStepper = Stepper(page, "Empieza en", "Una décima antes", "Una décima después", { Conversation.fmt(it) },
                t.atMs, 0, max(0, stickerMs - 100), 100, bigStep = 5000) { v -> t.atMs = v; changed() }

            if (t.sourceMs > stickerMs + 300) {
                page.subtitle("¿Qué parte del audio?")
                page.body("El audio dura ${Conversation.fmt(t.sourceMs)}. Tocá el botón de oído: suena el audio y tocás el mismo botón cuando empiece la parte que querés.", muted = true)
                lateinit var cutStepper: Stepper
                earButton = page.primary(EAR_TEXT) { findCutByEar(t) { cutStepper.value = t.cutStartMs; cutStepper.refresh(); changed() } }
                cutStepper = Stepper(page, "Toma el audio desde", "Medio segundo antes", "Medio segundo después", { Conversation.fmt(it) },
                    t.cutStartMs, 0, max(0, t.sourceMs - 100), 500, bigStep = 5000) { v -> t.cutStartMs = v; changed() }
            }

            page.subtitle("¿Cuánto suena?")
            val maxLen = max(500, min(StickerMaker.MAX_MS, t.sourceMs))
            Stepper(page, "Suena durante", "Medio segundo menos", "Medio segundo más", { Conversation.fmt(it) },
                t.lengthMs, min(500, maxLen), maxLen, 500, bigStep = 5000) { v -> t.lengthMs = v; changed() }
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

    /** Pantalla para agregar un sonido. */
    private fun addScreen() {
        page.title("Agregar un sonido")
        addStatus()
        page.colorCard("🎵", "Un audio o video del teléfono", "Música, nota de voz o el sonido de otro video.", Palette.AZUL) {
            pickSound.launch(arrayOf("audio/*", "video/*"))
        }
        recordButton = page.primary(if (recorder != null) STOP_REC_TEXT else REC_TEXT) { toggleRecording() }
        page.body("Grabás hasta 30 segundos. Tocá el mismo botón para parar.", muted = true)
        clips.filter { it.hasSound && linkedTrack(it) == null }.forEach { c ->
            val name = if (clips.size == 1) "El sonido del video" else "El sonido de la imagen ${clips.indexOf(c) + 1}"
            page.colorCard("🎬", name, "Suena junto con esa imagen.", Palette.VIOLETA) {
                lifecycleScope.launch {
                    val t = clipTrack(c)
                    tracks.add(t)
                    say("Agregado.")
                    currentTrack = t; show(Screen.SONIDO, announce = "${trackTitle(t)} agregado")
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

    private fun copyFile(src: File, name: String): File =
        File(work, "$name-${System.nanoTime()}").also { src.copyTo(it) }

    /** Abre el proceso del bot: lo principal y todo lo demás que se mandó en el chat. */
    private fun loadProcess() {
        fromProcess = true
        val p = BotEngine.currentProcess(this)
        if (p == null) { say("No hay ningún proceso del bot para abrir."); show(Screen.INICIO); return }
        say("Abriendo el proceso…")
        show(Screen.INICIO)
        lifecycleScope.launch {
            try {
                // Copias propias: el bot puede seguir con otra cosa mientras editás.
                val main = withContext(Dispatchers.IO) { copyFile(p.visual, "proceso-imagen") }
                val c = addClip(main, withSound = false)
                if (p.ownSound) { c.startMs = p.start; c.lengthMs = p.length.coerceIn(MIN_CLIP, StickerMaker.MAX_MS) }
                if (c.hasSound && (p.ownSound || p.sound == null)) tracks.add(clipTrack(c))
                p.sound?.takeIf { !p.ownSound }?.let { snd ->
                    val t = newTrack(withContext(Dispatchers.IO) { copyFile(snd, "proceso-sonido") }, "sonido elegido")
                    t.cutStartMs = p.start; t.loop = p.repeat
                    t.lengthMs = min(p.length, max(100, t.availableMs))
                    tracks.add(t)
                }
                var failed = 0
                for ((kind, f) in p.extras) {
                    try {
                        val copy = withContext(Dispatchers.IO) { copyFile(f, "proceso-extra") }
                        if (kind == "audio") tracks.add(newTrack(copy, "audio ${tracks.count { it.clip == null } + 1}"))
                        else addClip(copy)
                    } catch (e: Exception) { failed++ }
                }
                // Varias imágenes: cada una dura lo suyo (los videos, lo que duran), sin pasar de 1 minuto entre todas.
                if (clips.size > 1) fitTotal(clips.first())
                previewFrames = null
                say("Listo. Tenés ${clipsText()} y ${tracksText()}." +
                    (if (failed > 0) " $failed de las cosas del proceso no se pudieron abrir." else ""))
            } catch (e: Exception) {
                say(e.message ?: "No pude abrir el proceso.")
            }
            show(Screen.INICIO, announce = statusText)
        }
    }

    private fun loadFromSimpleEditor() {
        val i = intent
        val v = File(i.getStringExtra(X_VISUAL)!!)
        say("Abriendo lo que tenías en el editor…")
        show(Screen.INICIO)
        lifecycleScope.launch {
            try {
                val ownSound = i.getBooleanExtra(X_OWN_SOUND, false)
                val other = i.getStringExtra(X_SOUND)?.let { File(it) }?.takeIf { it.exists() }
                val c = addClip(v, withSound = false)
                c.startMs = i.getLongExtra(X_VSTART, 0)
                c.lengthMs = i.getLongExtra(X_LENGTH, StickerMaker.MAX_MS).coerceIn(MIN_CLIP, StickerMaker.MAX_MS)
                if (c.hasSound && (ownSound || other == null)) tracks.add(clipTrack(c))
                if (!ownSound && other != null) {
                    val t = newTrack(other, "sonido elegido")
                    t.cutStartMs = i.getLongExtra(X_SOUND_START, 0)
                    t.loop = i.getBooleanExtra(X_REPEAT, false)
                    t.lengthMs = min(stickerMs, max(100, t.availableMs))
                    tracks.add(t)
                }
                previewFrames = null
                say("Listo. Tenés ${tracksText()}.")
            } catch (e: Exception) {
                say(e.message ?: "No pude abrir lo del editor.")
            }
            show(Screen.INICIO, announce = statusText)
        }
    }

    private fun loadVisual(uri: Uri) {
        stopAll()
        val replace = replaceClip
        replaceClip = null
        say("Abriendo…")
        lifecycleScope.launch {
            var opened: Clip? = null
            try {
                val f = withContext(Dispatchers.IO) { copyToCache(uri, "imagen") }
                val c = addClip(f, replace)
                opened = c
                previewFrames = null
                say("${c.label} ${if (replace != null) "puesto en lugar del anterior" else "agregado como imagen ${clips.indexOf(c) + 1}"}." +
                    when {
                        c.hasSound -> " Su sonido quedó como un sonido más."
                        tracks.isEmpty() -> " Ahora agregá un sonido."
                        else -> ""
                    })
            } catch (e: Exception) {
                say(e.message ?: "No pude abrir esa imagen o video.")
            }
            if (opened != null && (replace != null || clips.size > 1)) { currentClip = opened; show(Screen.IMAGEN, announce = statusText) }
            else show(Screen.INICIO, announce = statusText)
        }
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
                currentTrack = t; show(Screen.SONIDO, announce = "${trackTitle(t)} agregado")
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

    // ---------- Vista previa (cuadros chicos, iguales a los del sticker) ----------

    /** Vista previa: el mismo ritmo que el sticker (en los largos, pocos cuadros, para no llenar la memoria). */
    private fun previewFrameMs(cs: List<Clip>) = StickerMaker.frameMs(VisualSequence.totalMs(cs)).coerceAtLeast(100)

    private fun renderPreview() {
        previewJob?.cancel()
        if (clips.isEmpty()) { previewFrames = null; return }
        val snapshot = clips.map { c -> Clip(c.file, c.type, c.sourceMs, c.hasSound).also { it.startMs = c.startMs; it.lengthMs = c.lengthMs } }
        previewJob = lifecycleScope.launch {
            delay(250) // si se tocan varios botones seguidos, se arma una sola vez
            val frames = try {
                withContext(Dispatchers.Default) { VisualSequence.frames(snapshot, VisualSequence.totalMs(snapshot), previewFrameMs(snapshot), PREVIEW_SIZE) }
            } catch (e: Exception) { null } ?: return@launch
            previewFrames = frames
            if (mode == Mode.NONE) previewView?.setImageBitmap(frames.first())
        }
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
                currentTrack = t; show(Screen.SONIDO, announce = "${trackTitle(t)} agregada")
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
    private val VIDEO_EAR_TEXT = "👂 Elegir de oído desde dónde"
    private val MARK_NOW = "Tocá ahora para que empiece acá"

    private enum class Mode { NONE, PLAY, SOLO, MARK, EAR, VIDEO_EAR }
    private var mode = Mode.NONE
    private var playFrom = 0L
    private var playStartedAt = 0L
    private var markTarget: Track? = null

    private fun mixFor(solo: Track? = null, without: Track? = null): Pcm {
        val starts = VisualSequence.starts(clips)
        return Mixer.mix(tracks.filter { it !== without }, stickerMs, solo) { t ->
            val c = t.clip ?: return@mix null
            val i = clips.indexOf(c)
            if (i < 0) null else Mixer.Slot(starts[i], c.lengthMs, c.startMs, c.loopSpanMs)
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (mode != Mode.PLAY && mode != Mode.MARK && mode != Mode.SOLO) return
            val pos = playFrom + System.currentTimeMillis() - playStartedAt
            if (pos >= stickerMs) {
                if (mode == Mode.MARK) say("Terminó sin que toques. Probá de nuevo.")
                stopAll(); return
            }
            timeline?.playhead = pos
            previewFrames?.let { f -> previewView?.setImageBitmap(f[(pos / previewFrameMs(clips)).toInt().coerceIn(0, f.size - 1)]) }
            handler.postDelayed(this, 40)
        }
    }

    private fun togglePlay() {
        if (mode != Mode.NONE) { stopAll(); return }
        if (clips.isEmpty() && tracks.isEmpty()) { say("Primero elegí la imagen o agregá un sonido."); return }
        play(solo = null, from = 0)
        if (mode == Mode.PLAY) playButton?.text = STOP_TEXT
    }

    private fun toggleSolo(t: Track) {
        if (mode != Mode.NONE) { stopAll(); return }
        val from = t.clip?.let { c -> VisualSequence.starts(clips).getOrElse(clips.indexOf(c)) { 0 } } ?: t.atMs
        play(solo = t, from = min(from, max(0, stickerMs - 100)), m = Mode.SOLO)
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

    private fun earPlay(f: File, fromMs: Long) {
        val p = earPlayer ?: ExoPlayer.Builder(this).build().also { earPlayer = it }
        p.setMediaItem(MediaItem.fromUri(Uri.fromFile(f))); p.prepare(); p.seekTo(fromMs); p.volume = 1f; p.play()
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
        earPlay(t.file, t.cutStartMs)
        mode = Mode.EAR
        earButton?.text = MARK_NOW
    }

    /** Reproduce el video con su sonido; al tocar de nuevo, la imagen empieza ahí. */
    private fun clipStartByEar(c: Clip, done: () -> Unit) {
        if (mode == Mode.VIDEO_EAR) {
            val pos = earPlayer?.currentPosition ?: c.startMs
            stopAll()
            c.startMs = (Math.round(pos / 100.0) * 100).coerceIn(0, max(0, c.sourceMs - MIN_CLIP))
            done()
            say("Listo: toma el video desde ${Conversation.fmt(c.startMs)}.")
            return
        }
        stopAll()
        earPlay(c.file, c.startMs)
        mode = Mode.VIDEO_EAR
        videoEarButton?.text = MARK_NOW
    }

    private fun stopAll() {
        mode = Mode.NONE
        handler.removeCallbacks(tick)
        audio?.let { try { it.stop() } catch (_: Exception) {}; it.release() }
        audio = null
        earPlayer?.pause()
        timeline?.playhead = -1
        previewFrames?.firstOrNull()?.let { previewView?.setImageBitmap(it) }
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
            msg.startsWith("Leyendo el") -> 30
            msg.startsWith("Preparando el audio") -> 82
            else -> null
        }
    }

    private fun send() {
        if (sending) return
        if (clips.isEmpty()) { sendStatus?.text = "Primero elegí la imagen: tocá «Elegir la imagen»."; return }
        if (tracks.isEmpty()) { sendStatus?.text = "Agregá al menos un sonido."; return }
        val testBuild = applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        if (!BotEngine.isLinked && !testBuild) { sendStatus?.text = "Primero vinculá tu WhatsApp en la pantalla principal."; return }
        stopAll()
        sending = true; sendButton?.isEnabled = false; sendButton?.text = "Mandando…"
        showProgress("Mezclando los sonidos…", 5)
        val list = clips.toList()
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val progress: (String) -> Unit = { msg -> runOnUiThread { showProgress(msg, percentFor(msg)) } }
                    val st = StickerMaker.makeSequence(list, mixFor(), work, stickerText, progress)
                    runOnUiThread { showProgress("Mandando a WhatsApp…", 90) }
                    BotEngine.sendSticker(st, stickerDescription(description, stickerText), StickerAuthor.get(this@TracksActivity))
                }
                if (fromProcess) BotEngine.finishProcessInApp()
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
            val starts = VisualSequence.starts(clips)
            clips.forEachIndexed { i, clip ->
                paint.color = if (i % 2 == 0) Palette.VIOLETA else 0xFF9C7BD6.toInt()
                c.drawRoundRect(RectF(x(starts[i]) + 1, y, x(starts[i] + clip.lengthMs) - 1, y + rowH), 8f, 8f, paint)
            }
            y += rowH + gap
            tracks.forEachIndexed { i, t ->
                paint.color = colors[i % colors.size]
                paint.alpha = if (t.volume == 0) 70 else 255
                val cl = t.clip
                val (start, end) = if (cl != null) {
                    val k = clips.indexOf(cl); if (k < 0) 0L to 0L else starts[k] to starts[k] + cl.lengthMs
                } else t.atMs to t.endMs(stickerMs)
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
