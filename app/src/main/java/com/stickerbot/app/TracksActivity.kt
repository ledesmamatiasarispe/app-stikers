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
import android.widget.TextView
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
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.slider.Slider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.min
import com.google.android.material.R as M

/**
 * Editor de pistas: una pista de imagen (video, sticker o foto) y varias pistas de sonido que se mezclan.
 * Cada pista de sonido tiene en qué momento entra, desde dónde del archivo, cuánto suena, si se repite y su volumen.
 * Para sincronizar de oído: «Marcar la entrada de oído» reproduce el resto y se toca en el momento justo.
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

    private val work by lazy { File(cacheDir, "pistas").apply { mkdirs() } }
    private var visual: File? = null
    private var kind = Kind.VIDEO
    private var videoMs = 0L
    private var videoHasSound = false
    private var videoStartMs = 0L
    private var stickerMs = StickerMaker.MAX_MS
    private val tracks = mutableListOf<Track>()
    private var selected: Track? = null
    private var fine = false // pasos de una décima en vez de medio segundo
    private val step get() = if (fine) 100L else 500L

    private lateinit var page: LinearLayout
    private lateinit var status: TextView
    private lateinit var imageBox: LinearLayout
    private lateinit var tracksBox: LinearLayout
    private lateinit var panel: LinearLayout
    private lateinit var addBox: LinearLayout
    private lateinit var timeline: TimelineView
    private lateinit var previewBox: FrameLayout
    private lateinit var playButton: MaterialButton
    private lateinit var precisionButton: MaterialButton
    private var cursorStepper: Stepper? = null
    private var cursorMs = 0L

    private var player: ExoPlayer? = null
    private var stickerView: ImageView? = null
    private var audio: AudioTrack? = null
    private var earPlayer: ExoPlayer? = null
    private val handler = Handler(Looper.getMainLooper())

    private val pickVisual = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> uri?.let { loadVisual(it) } }
    private val pickSound = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { addSoundFile(it) } }
    private val askMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startRecording() else status.text = "Sin permiso del micrófono no puedo grabar."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        BotEngine.init(this)
        page = scrollPage(back = true)
        supportActionBar?.setDisplayShowTitleEnabled(false)
        page.title("Editor de pistas")
        page.body("Una pista de imagen y varias de sonido que suenan juntas. Movés cada sonido al momento justo y lo mandás como sticker.")
        status = page.live()

        previewBox = FrameLayout(this).apply { setBackgroundColor(0xFF000000.toInt()) }
        page.addView(previewBox, LinearLayout.LayoutParams(MATCH, dp(240)).apply { topMargin = dp(12) })
        timeline = TimelineView(this)
        page.addView(timeline, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })
        playButton = page.primary("Reproducir todo") { togglePlay() }
        cursorBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        page.addView(cursorBox)
        precisionButton = page.secondary("") { fine = !fine; refreshPrecision(); rebuildAll() }
        refreshPrecision()

        page.subtitle("Duración del sticker")
        lengthBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        page.addView(lengthBox)

        page.subtitle("Imagen")
        imageBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        page.addView(imageBox)

        page.subtitle("Pistas de sonido")
        tracksBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        page.addView(tracksBox)
        panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        page.addView(panel)
        addBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        page.addView(addBox)

        page.space(8)
        sendButton = page.primary(SEND_TEXT) { send() }
        sendProgress = LinearProgressIndicator(this).apply {
            max = 100; trackCornerRadius = dp(4); trackThickness = dp(8); visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        page.addView(sendProgress, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(12) })
        sendStatus = page.live()

        if (intent?.hasExtra(X_VISUAL) == true) loadFromSimpleEditor() else rebuildAll()
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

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
        status.text = "Abriendo lo que tenías en el editor…"
        lifecycleScope.launch {
            try {
                setVisual(v, if (sticker) Kind.STILL else Kind.VIDEO)
                videoStartMs = i.getLongExtra(X_VSTART, 0)
                stickerMs = i.getLongExtra(X_LENGTH, StickerMaker.MAX_MS).coerceIn(500, StickerMaker.MAX_MS)
                if (!i.getBooleanExtra(X_OWN_SOUND, false) && videoHasSound) {
                    tracks.firstOrNull { it.followsVideo }?.volume = 0 // el sonido del video queda, pero mudo
                }
                i.getStringExtra(X_SOUND)?.let { File(it) }?.takeIf { it.exists() }?.let { snd ->
                    val t = newTrack(snd, "Sonido elegido")
                    t.cutStartMs = i.getLongExtra(X_SOUND_START, 0)
                    t.loop = i.getBooleanExtra(X_REPEAT, false)
                    t.lengthMs = min(stickerMs, max(100, t.availableMs))
                    if (i.getBooleanExtra(X_OWN_SOUND, false)) t.volume = 0
                    tracks.add(t); selected = t
                }
                rebuildAll()
                status.text = "Listo. Tenés ${tracksText()}."
            } catch (e: Exception) {
                status.text = e.message ?: "No pude abrir lo del editor."
                rebuildAll()
            }
        }
    }

    private fun loadVisual(uri: Uri) {
        stopAll()
        status.text = "Abriendo la imagen…"
        lifecycleScope.launch {
            try {
                val f = withContext(Dispatchers.IO) { copyToCache(uri, "imagen") }
                val k = withContext(Dispatchers.IO) { StickerMaker.kindOf(f) }
                setVisual(f, if (k == StickerMaker.Kind.VIDEO) Kind.VIDEO else Kind.STILL)
                rebuildAll()
                status.text = if (kind == Kind.VIDEO) "Video de ${Conversation.fmt(videoMs)} cargado." +
                        (if (videoHasSound) " Su sonido quedó como una pista." else " No tiene sonido: agregá una pista de sonido.")
                    else "Imagen cargada. Agregá una pista de sonido."
            } catch (e: Exception) {
                status.text = e.message ?: "No pude abrir esa imagen o video."
            }
        }
    }

    /** Cambia la imagen. Si es un video con sonido, su sonido pasa a ser una pista (pegada a la imagen). */
    private suspend fun setVisual(f: File, k: Kind) {
        val ms = if (k == Kind.VIDEO) withContext(Dispatchers.IO) { StickerMaker.videoDurationMs(f) } else 0
        if (k == Kind.VIDEO && ms <= 0) throw StickerException("No pude leer ese video.")
        tracks.removeAll { it.followsVideo }
        visual = f; kind = k; videoMs = ms; videoStartMs = 0
        if (k == Kind.VIDEO && tracks.isEmpty()) stickerMs = min(StickerMaker.MAX_MS, ms).coerceAtLeast(500)
        videoHasSound = k == Kind.VIDEO && withContext(Dispatchers.IO) { Audio.hasAudio(f) }
        if (videoHasSound) {
            val t = Track("Sonido del video", f, withContext(Dispatchers.IO) { Audio.durationMs(f) }, followsVideo = true)
            t.pcm = withContext(Dispatchers.IO) { Audio.decode(f, 0, Mixer.MAX_SOURCE_MS) }
            tracks.add(0, t)
            if (selected == null) selected = t
        }
    }

    private suspend fun newTrack(f: File, name: String): Track {
        if (!withContext(Dispatchers.IO) { Audio.hasAudio(f) }) throw StickerException("Ese archivo no tiene sonido.")
        val ms = withContext(Dispatchers.IO) { Audio.durationMs(f) }
        val t = Track(name, f, ms)
        t.pcm = withContext(Dispatchers.IO) { Audio.decode(f, 0, Mixer.MAX_SOURCE_MS) }
        val real = t.pcm!!.durationMs
        return if (real in 1 until ms) Track(name, f, real).also { it.pcm = t.pcm } else t
    }

    private fun addSoundFile(uri: Uri) {
        stopAll()
        status.text = "Preparando el sonido…"
        val name = displayName(uri) ?: "Sonido ${tracks.size + 1}"
        lifecycleScope.launch {
            try {
                val f = withContext(Dispatchers.IO) { copyToCache(uri, "sonido") }
                val t = newTrack(f, name)
                tracks.add(t); selected = t
                rebuildAll()
                status.text = "Pista agregada: $name, dura ${Conversation.fmt(t.sourceMs)}. Entra al principio; abajo la podés mover."
            } catch (e: Exception) {
                status.text = e.message ?: "No pude abrir ese sonido."
            }
        }
    }

    private fun displayName(uri: Uri): String? = try {
        contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.substringBeforeLast('.') else null
        }
    } catch (e: Exception) { null }

    private fun tracksText(): String = when (tracks.size) {
        0 -> "ninguna pista de sonido"
        1 -> "una pista de sonido"
        else -> "${tracks.size} pistas de sonido"
    }

    // ---------- Grabar con el micrófono ----------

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
            recordButton?.text = "⏹ Parar la grabación"
            recordButton?.contentDescription = "Parar la grabación. Grabando."
            // Corta solo a los 30 segundos, por si se olvida.
            handler.postDelayed({ if (recorder != null) stopRecording() }, 30_000)
        } catch (e: Exception) {
            recorder = null
            status.text = "No pude usar el micrófono."
        }
    }

    private fun stopRecording() {
        val r = recorder ?: return
        recorder = null
        val ok = try { r.stop(); true } catch (e: Exception) { false } finally { r.release() }
        recordButton?.text = "🎙 Grabar con el micrófono"
        recordButton?.contentDescription = null
        val f = recordFile
        if (!ok || f == null || System.currentTimeMillis() - recordStartedAt < 400) { status.text = "La grabación fue muy corta."; return }
        lifecycleScope.launch {
            try {
                val n = tracks.count { it.name.startsWith("Grabación") } + 1
                val t = newTrack(f, "Grabación $n")
                tracks.add(t); selected = t
                rebuildAll()
                status.text = "Grabación de ${Conversation.fmt(t.sourceMs)} agregada como pista."
            } catch (e: Exception) {
                status.text = e.message ?: "No pude usar la grabación."
            }
        }
    }

    // ---------- Pantalla ----------

    private lateinit var cursorBox: LinearLayout
    private lateinit var lengthBox: LinearLayout

    private fun refreshPrecision() {
        precisionButton.text = if (fine) "Pasos de una décima de segundo (tocá para pasos de medio segundo)"
                               else "Pasos de medio segundo (tocá para pasos de una décima)"
    }

    private fun rebuildAll() {
        buildPreview()
        buildCursor()
        buildLength()
        buildImage()
        buildTracks()
        buildPanel()
        buildAdd()
        timeline.refresh()
    }

    private var previewOf: File? = null

    private fun buildPreview() {
        val v = visual
        if (v == previewOf) return
        previewOf = v
        previewBox.removeAllViews()
        player?.release(); player = null; stickerView = null
        if (v == null) {
            previewBox.addView(TextView(this).apply {
                text = "Todavía no hay imagen"; setTextColor(0xFFFFFFFF.toInt()); gravity = android.view.Gravity.CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            })
            return
        }
        if (kind == Kind.VIDEO) {
            val p = ExoPlayer.Builder(this).build().also { player = it }
            p.setMediaItem(MediaItem.fromUri(Uri.fromFile(v))); p.volume = 0f; p.prepare(); p.seekTo(videoStartMs)
            previewBox.addView(PlayerView(this).apply {
                player = p; useController = false; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            })
        } else {
            val iv = ImageView(this).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = "Vista previa de la imagen"
                setImageDrawable(ImageDecoder.decodeDrawable(ImageDecoder.createSource(v)))
            }
            stickerView = iv; previewBox.addView(iv)
        }
    }

    private fun buildCursor() {
        cursorBox.removeAllViews()
        cursorMs = cursorMs.coerceIn(0, max(0, stickerMs - 100))
        cursorStepper = Stepper(cursorBox, "Reproducir desde", "Reproducir desde antes", "Reproducir desde después",
            { Conversation.fmt(it) }, cursorMs, 0, max(0, stickerMs - 100), step) { v -> cursorMs = v; timeline.refresh() }
    }

    private fun buildLength() {
        lengthBox.removeAllViews()
        Stepper(lengthBox, "El sticker dura", "Más corto", "Más largo", { Conversation.fmt(it) },
            stickerMs, 500, StickerMaker.MAX_MS, step) { v ->
            stickerMs = v
            buildCursor(); buildTracks(); buildPanel(); timeline.refresh()
        }
    }

    private fun buildImage() {
        imageBox.removeAllViews()
        val v = visual
        imageBox.body(when {
            v == null -> "Elegí un video, un sticker o una foto."
            kind == Kind.VIDEO -> "Video de ${Conversation.fmt(videoMs)}." +
                    if (videoMs - videoStartMs < stickerMs) " Desde donde empieza es más corto que el sticker: se repite." else ""
            else -> "Sticker o foto."
        }, muted = true)
        imageBox.secondary(if (v == null) "Elegir la imagen (video, sticker o foto)" else "Cambiar la imagen") {
            pickVisual.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
        }
        if (v != null && kind == Kind.VIDEO && videoMs > 600) {
            val maxStart = max(0, videoMs - 500)
            var stepper: Stepper? = null
            val slider = timeSlider(maxStart, videoStartMs, "Desde qué momento del video empieza el sticker") { ms ->
                videoStartMs = ms; stepper?.let { it.value = ms; it.refresh() }; player?.seekTo(ms); timeline.refresh()
            }
            stepper = Stepper(imageBox, "El video empieza en", "Empezar antes", "Empezar después", { Conversation.fmt(it) },
                videoStartMs, 0, maxStart, step) { ms ->
                videoStartMs = ms; slider.value = ms / 1000f; player?.seekTo(ms); timeline.refresh()
            }
            imageBox.addView(slider, LinearLayout.LayoutParams(MATCH, dp(56)))
        }
    }

    /** Barra simple (un tope) en segundos. */
    private fun timeSlider(maxMs: Long, value: Long, description: String, onMove: (Long) -> Unit): Slider =
        Slider(this).apply {
            valueFrom = 0f
            valueTo = max(maxMs / 1000f, 0.1f)
            this.value = (value / 1000f).coerceIn(valueFrom, valueTo)
            setLabelFormatter { Conversation.fmt((it * 1000).toLong()) }
            contentDescription = description
            addOnChangeListener { _, v, fromUser -> if (fromUser) onMove((v * 1000).toLong()) }
        }

    private fun summary(t: Track): String {
        val vol = if (t.volume == 0) "muda" else "volumen ${t.volume} %"
        if (t.followsVideo) return "Va pegado a la imagen, $vol."
        val end = t.endMs(stickerMs)
        if (t.atMs >= stickerMs) return "Entra después de que termina el sticker: no se escucha. $vol."
        val desde = if (t.sourceMs > stickerMs + 300) ", toma el sonido desde ${Conversation.fmt(t.cutStartMs)}" else ""
        return "Entra en ${Conversation.fmt(t.atMs)} y suena hasta ${Conversation.fmt(end)}" +
            (if (t.loop) ", repitiendo" else "") + "$desde, $vol."
    }

    private fun buildTracks() {
        tracksBox.removeAllViews()
        if (tracks.isEmpty()) { tracksBox.body("Todavía no hay ninguna. Agregá una más abajo.", muted = true); return }
        tracks.forEachIndexed { i, t ->
            tracksBox.choiceCard(if (t.followsVideo) "🎬" else "🎵", "Pista ${i + 1}: ${t.name}", summary(t), selected = t === selected) {
                stopAll()
                selected = t
                buildTracks(); buildPanel(); timeline.refresh()
                status.text = "Pista ${i + 1} elegida. Sus ajustes están debajo de la lista."
            }
        }
    }

    private var markButton: MaterialButton? = null
    private var earButton: MaterialButton? = null

    private fun buildPanel() {
        panel.removeAllViews()
        markButton = null; earButton = null
        val t = selected?.takeIf { it in tracks } ?: return
        val n = tracks.indexOf(t) + 1
        panel.subtitle("Ajustes de la pista $n: ${t.name}")
        val sum = panel.live(summary(t))
        val changed = { sum.text = summary(t); timeline.refresh(); refreshTrackCard(t) }

        panel.secondary("Escuchar solo esta pista") { play(solo = t, from = if (t.followsVideo) 0 else t.atMs) }

        if (!t.followsVideo) {
            val atStepper = Stepper(panel, "Entra en", "Que entre antes", "Que entre después", { Conversation.fmt(it) },
                t.atMs, 0, max(0, stickerMs - 100), step) { v -> t.atMs = v; changed() }
            markButton = panel.secondary("Marcar la entrada de oído") { markEntry(t) { atStepper.value = t.atMs; atStepper.refresh(); changed() } }
            panel.body("Suena todo lo demás desde el principio; tocá de nuevo este botón justo cuando esta pista tenga que entrar.", muted = true)

            if (t.sourceMs > 600) {
                val maxCut = max(0, t.sourceMs - 100)
                var cutStepper: Stepper? = null
                val slider = timeSlider(maxCut, t.cutStartMs, "Desde qué momento del archivo se toma el sonido") { v ->
                    t.cutStartMs = v; cutStepper?.let { it.value = v; it.refresh() }; changed()
                }
                cutStepper = Stepper(panel, "Toma el sonido desde", "Desde antes", "Desde después", { Conversation.fmt(it) },
                    t.cutStartMs, 0, maxCut, step) { v -> t.cutStartMs = v; slider.value = v / 1000f; changed() }
                if (t.sourceMs > 10_000) panel.addView(slider, LinearLayout.LayoutParams(MATCH, dp(56)))
                earButton = panel.secondary("Buscar desde dónde, de oído") {
                    findCutByEar(t) { cutStepper?.let { it.value = t.cutStartMs; it.refresh() }; slider.value = t.cutStartMs / 1000f; changed() }
                }
            }

            Stepper(panel, if (t.loop) "Largo del pedazo que se repite" else "Suena durante", "Menos", "Más",
                { Conversation.fmt(it) }, t.lengthMs, 100, max(100, min(StickerMaker.MAX_MS, t.sourceMs)), step) { v -> t.lengthMs = v; changed() }

            val loopBtn = panel.secondary("") {}
            fun paintLoop() {
                loopBtn.text = (if (t.loop) "✓ " else "") + "Repetir hasta el final del sticker"
                loopBtn.contentDescription = "Repetir hasta el final del sticker. " + if (t.loop) "Activado." else "Desactivado."
            }
            paintLoop()
            loopBtn.setOnClickListener { t.loop = !t.loop; paintLoop(); buildPanel(); changed() }
        }

        Stepper(panel, "Volumen", "Bajar el volumen", "Subir el volumen", { if (it == 0L) "Muda" else "$it %" },
            t.volume.toLong(), 0, 200, 10) { v -> t.volume = v.toInt(); changed() }

        if (n > 1) panel.secondary("Subir la pista en la lista") { move(t, -1) }
        if (n < tracks.size) panel.secondary("Bajar la pista en la lista") { move(t, +1) }
        panel.secondary("Quitar esta pista") {
            confirm("¿Quitar la pista $n (${t.name})?", "Quitar") {
                stopAll(); tracks.remove(t); selected = tracks.firstOrNull(); rebuildAll()
                status.text = "Pista quitada. Quedan ${tracksText()}."
            }
        }
    }

    private fun refreshTrackCard(t: Track) {
        val i = tracks.indexOf(t)
        val card = tracksBox.getChildAt(i) as? com.google.android.material.card.MaterialCardView ?: return
        card.contentDescription = "Pista ${i + 1}: ${t.name}. ${summary(t)}"
        ((card.getChildAt(0) as? LinearLayout)?.getChildAt(1) as? LinearLayout)?.let { texts ->
            (texts.getChildAt(1) as? TextView)?.text = summary(t)
        }
    }

    private fun move(t: Track, d: Int) {
        val i = tracks.indexOf(t); val j = i + d
        if (j !in tracks.indices) return
        tracks.removeAt(i); tracks.add(j, t)
        buildTracks(); buildPanel(); timeline.refresh()
        status.text = "Ahora es la pista ${j + 1}."
    }

    private fun buildAdd() {
        addBox.removeAllViews()
        addBox.subtitle("Agregar una pista")
        if (tracks.size >= MAX_TRACKS) { addBox.body("Llegaste al máximo de $MAX_TRACKS pistas.", muted = true); return }
        addBox.secondary("🎵 Agregar un audio o video") { pickSound.launch(arrayOf("audio/*", "video/*")) }
        recordButton = addBox.secondary(if (recorder != null) "⏹ Parar la grabación" else "🎙 Grabar con el micrófono") { toggleRecording() }
        val v = visual
        if (v != null && kind == Kind.VIDEO && videoHasSound && tracks.none { it.followsVideo }) {
            addBox.secondary("🎬 Volver a poner el sonido del video") {
                lifecycleScope.launch {
                    val t = Track("Sonido del video", v, withContext(Dispatchers.IO) { Audio.durationMs(v) }, followsVideo = true)
                    t.pcm = withContext(Dispatchers.IO) { Audio.decode(v, 0, Mixer.MAX_SOURCE_MS) }
                    tracks.add(0, t); selected = t; rebuildAll()
                    status.text = "El sonido del video volvió a ser la pista 1."
                }
            }
        }
    }

    // ---------- Reproducir ----------

    private enum class Mode { NONE, PLAY, MARK, EAR }
    private var mode = Mode.NONE
    private var playFrom = 0L
    private var playStartedAt = 0L
    private var markTarget: Track? = null
    private var markDone: (() -> Unit)? = null

    private fun mixFor(solo: Track? = null, without: Track? = null): Pcm =
        Mixer.mix(tracks.filter { it !== without }, stickerMs, videoStartMs, max(videoMs, 1), solo)

    private val tick = object : Runnable {
        override fun run() {
            if (mode != Mode.PLAY && mode != Mode.MARK) return
            val pos = playFrom + System.currentTimeMillis() - playStartedAt
            if (pos >= stickerMs) {
                if (mode == Mode.MARK) status.text = "Terminó sin que marques. Probá de nuevo."
                stopAll(); return
            }
            timeline.playhead = pos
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
        if (visual == null && tracks.isEmpty()) { status.text = "Primero elegí la imagen o agregá un sonido."; return }
        play(solo = null, from = cursorMs)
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
            p.seekTo(videoStartMs + from % span); p.play()
        }
        (stickerView?.drawable as? AnimatedImageDrawable)?.start()
        audio?.play()
        mode = m; playFrom = from; playStartedAt = System.currentTimeMillis()
        if (m == Mode.PLAY) playButton.text = "Pausar"
        handler.removeCallbacks(tick); handler.post(tick)
    }

    /** Suena todo lo demás desde el principio; al tocar de nuevo, la pista entra en ese momento. */
    private fun markEntry(t: Track, done: () -> Unit) {
        if (mode == Mode.MARK && markTarget === t) {
            val pos = playFrom + System.currentTimeMillis() - playStartedAt
            stopAll()
            t.atMs = (Math.round(pos / 100.0) * 100).coerceIn(0, max(0, stickerMs - 100))
            done()
            status.text = "Listo: la pista entra en ${Conversation.fmt(t.atMs)}. Escuchá todo para ver cómo quedó."
            return
        }
        markTarget = t; markDone = done
        play(solo = null, from = 0, without = t, m = Mode.MARK)
        markButton?.text = "Tocá ahora para que entre acá"
        status.text = "Sonando. Tocá el botón cuando tenga que entrar la pista."
    }

    /** Reproduce el archivo desde donde está el corte; al tocar de nuevo, el corte queda ahí. */
    private fun findCutByEar(t: Track, done: () -> Unit) {
        if (mode == Mode.EAR) {
            val pos = earPlayer?.currentPosition ?: t.cutStartMs
            stopAll()
            t.cutStartMs = (Math.round(pos / 100.0) * 100).coerceIn(0, max(0, t.sourceMs - 100))
            done()
            status.text = "Listo: el sonido se toma desde ${Conversation.fmt(t.cutStartMs)}."
            return
        }
        stopAll()
        val p = earPlayer ?: ExoPlayer.Builder(this).build().also { earPlayer = it }
        p.setMediaItem(MediaItem.fromUri(Uri.fromFile(t.file))); p.prepare(); p.seekTo(t.cutStartMs); p.volume = 1f; p.play()
        mode = Mode.EAR
        earButton?.text = "Tocá ahora: que empiece acá"
        status.text = "Sonando el archivo desde ${Conversation.fmt(t.cutStartMs)}. Tocá el botón cuando empiece la parte que querés."
    }

    private fun stopAll() {
        if (mode == Mode.NONE && audio == null) return
        mode = Mode.NONE
        handler.removeCallbacks(tick)
        audio?.let { try { it.stop() } catch (_: Exception) {}; it.release() }
        audio = null
        earPlayer?.pause()
        player?.pause(); player?.seekTo(videoStartMs)
        (stickerView?.drawable as? AnimatedImageDrawable)?.stop()
        timeline.playhead = -1
        playButton.text = "Reproducir todo"
        markButton?.text = "Marcar la entrada de oído"
        earButton?.text = "Buscar desde dónde, de oído"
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
        val v = visual ?: run { sendStatus?.text = "Primero elegí la imagen."; return }
        if (tracks.isEmpty()) { sendStatus?.text = "Agregá al menos una pista de sonido."; return }
        val testBuild = applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        if (!BotEngine.isLinked && !testBuild) { sendStatus?.text = "Primero vinculá tu WhatsApp en la pantalla principal."; return }
        stopAll()
        sending = true; sendButton?.isEnabled = false; sendButton?.text = "Mandando…"
        showProgress("Mezclando las pistas…", 5)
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
        private val rowH = ctx.dp(22).toFloat()
        private val gap = ctx.dp(6).toFloat()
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
            // Imagen
            paint.color = Palette.VIOLETA
            if (visual != null) c.drawRoundRect(RectF(0f, y, w, y + rowH), 8f, 8f, paint)
            y += rowH + gap
            tracks.forEachIndexed { i, t ->
                paint.color = colors[i % colors.size]
                paint.alpha = if (t.volume == 0) 70 else 255
                val start = if (t.followsVideo) 0 else t.atMs
                val end = if (t.followsVideo) stickerMs else t.endMs(stickerMs)
                if (end > start) c.drawRoundRect(RectF(x(start), y, x(end), y + rowH), 8f, 8f, paint)
                if (t === selected) {
                    paint.alpha = 255; paint.style = Paint.Style.STROKE; paint.strokeWidth = 4f
                    paint.color = context.themeColor(M.attr.colorOnSurface)
                    c.drawRoundRect(RectF(0f, y - 2, w, y + rowH + 2), 8f, 8f, paint)
                    paint.style = Paint.Style.FILL
                }
                paint.alpha = 255
                y += rowH + gap
            }
            val ph = if (playhead >= 0) playhead else cursorMs
            paint.color = if (playhead >= 0) Palette.ROJO else context.themeColor(M.attr.colorOutline)
            c.drawRect(x(ph) - 2, 0f, x(ph) + 2, height.toFloat(), paint)
        }
    }
}
