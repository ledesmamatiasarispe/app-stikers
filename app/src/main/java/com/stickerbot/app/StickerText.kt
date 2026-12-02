package com.stickerbot.app

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Editable
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextWatcher
import android.widget.LinearLayout
import com.google.android.material.button.MaterialButton
import java.util.IdentityHashMap

/**
 * Texto propio encima del sticker (estilo meme: letra gruesa con borde, para que se lea sobre cualquier imagen).
 * Se ve durante todo el sticker.
 */
data class StickerText(
    val text: String,
    val position: Position = Position.ABAJO,
    val size: Size = Size.MEDIANO,
    val color: Color = Color.BLANCO,
) {
    enum class Position(val label: String) { ARRIBA("Arriba"), MEDIO("En el medio"), ABAJO("Abajo") }
    enum class Size(val label: String, val px: Float) { CHICO("Chico", 44f), MEDIANO("Mediano", 62f), GRANDE("Grande", 84f) }
    enum class Color(val label: String, val fill: Int, val border: Int) {
        BLANCO("Blanco", 0xFFFFFFFF.toInt(), 0xFF000000.toInt()),
        AMARILLO("Amarillo", 0xFFFFE000.toInt(), 0xFF000000.toInt()),
        NEGRO("Negro", 0xFF000000.toInt(), 0xFFFFFFFF.toInt()),
        ROJO("Rojo", 0xFFE53935.toInt(), 0xFFFFFFFF.toInt()),
    }

    val isEmpty get() = text.isBlank()

    /** Cómo lo cuenta TalkBack: «"Hola", abajo, mediano, blanco». */
    fun describe() = if (isEmpty) "sin texto"
        else "«${text.trim()}», ${position.label.lowercase()}, ${size.label.lowercase()}, ${color.label.lowercase()}"

    /** Capa transparente de size x size con el texto dibujado (para poner encima de cada cuadro o de la vista previa). */
    fun layer(size: Int = StickerMaker.SIZE): Bitmap {
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        if (isEmpty) return out
        val k = size / 512f
        val margin = 22f * k
        val width = (size - 2 * margin).toInt()
        // Lugar disponible: arriba o abajo, hasta 40 % del alto; en el medio, casi todo.
        val maxH = if (position == Position.MEDIO) size - 2 * margin else size * 0.40f
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            strokeJoin = Paint.Join.ROUND
        }
        val t = text.trim()
        var px = this.size.px * k
        var layout: StaticLayout
        // Si no entra, se achica la letra hasta que entre.
        while (true) {
            paint.textSize = px
            layout = StaticLayout.Builder.obtain(t, 0, t.length, paint, width)
                .setAlignment(Layout.Alignment.ALIGN_CENTER).setLineSpacing(0f, 0.95f).setIncludePad(false).build()
            val widest = (0 until layout.lineCount).maxOf { layout.getLineWidth(it) }
            if ((layout.height <= maxH && widest <= width) || px <= 14f * k) break
            px *= 0.9f
        }
        val top = when (position) {
            Position.ARRIBA -> margin
            Position.MEDIO -> (size - layout.height) / 2f
            Position.ABAJO -> size - margin - layout.height
        }
        val c = Canvas(out)
        c.translate(margin, top)
        // Primero el borde (más grueso), después el relleno encima.
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = px * 0.16f
        paint.color = color.border
        layout.draw(c)
        paint.style = Paint.Style.FILL
        paint.color = color.fill
        layout.draw(c)
        return out
    }

    /** Pone el texto encima de cada cuadro. Los cuadros repetidos (el mismo Bitmap) se dibujan una sola vez. */
    fun applyTo(frames: List<Bitmap>): List<Bitmap> {
        if (isEmpty || frames.isEmpty()) return frames
        val lay = layer(frames[0].width)
        val done = IdentityHashMap<Bitmap, Bitmap>()
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        return frames.map { f ->
            done.getOrPut(f) {
                val m = if (f.isMutable) f else f.copy(Bitmap.Config.ARGB_8888, true)
                Canvas(m).drawBitmap(lay, null, android.graphics.Rect(0, 0, m.width, m.height), paint)
                m
            }
        }
    }

    fun putIn(i: Intent): Intent = i.putExtra(X_TEXT, text).putExtra(X_POS, position.name)
        .putExtra(X_SIZE, size.name).putExtra(X_COLOR, color.name)

    companion object {
        private const val X_TEXT = "texto"
        private const val X_POS = "textoPosicion"
        private const val X_SIZE = "textoTamano"
        private const val X_COLOR = "textoColor"

        fun from(i: Intent?): StickerText? {
            val t = i?.getStringExtra(X_TEXT)?.takeIf { it.isNotBlank() } ?: return null
            return StickerText(t,
                runCatching { Position.valueOf(i.getStringExtra(X_POS)!!) }.getOrDefault(Position.ABAJO),
                runCatching { Size.valueOf(i.getStringExtra(X_SIZE)!!) }.getOrDefault(Size.MEDIANO),
                runCatching { Color.valueOf(i.getStringExtra(X_COLOR)!!) }.getOrDefault(Color.BLANCO))
        }
    }
}

/** Descripción a mandar: la escrita; si no hay, el texto que se ve en el sticker (así igual se puede leer). */
fun stickerDescription(written: String?, text: StickerText?): String =
    written?.trim()?.takeIf { it.isNotEmpty() } ?: text?.takeUnless { it.isEmpty }?.text?.trim()?.replace('\n', ' ') ?: ""

/** Campo para la descripción del sticker. */
fun LinearLayout.descriptionField(initial: String?, onChange: (String) -> Unit) {
    val field = textField("Descripción del sticker",
        "Aparece en la ventana que se abre al tocar el sticker en WhatsApp, y TalkBack la lee. No se ve en la imagen. Si la dejás vacía y el sticker tiene texto, se usa ese texto.",
        initial ?: "")
    field.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
        android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
    field.maxLines = 4
    field.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun afterTextChanged(s: Editable?) { onChange(s?.toString() ?: "") }
    })
}

/** Autor del sticker: se recuerda para los próximos. */
object StickerAuthor {
    private fun prefs(ctx: android.content.Context) = ctx.getSharedPreferences("sticker", android.content.Context.MODE_PRIVATE)
    fun get(ctx: android.content.Context) = prefs(ctx).getString("autor", "") ?: ""
    fun set(ctx: android.content.Context, v: String) = prefs(ctx).edit().putString("autor", v.trim()).apply()
}

/** Campo para el autor (aparece debajo de la descripción, en la ventana del sticker). */
fun LinearLayout.authorField() {
    val field = textField("Autor", "Aparece debajo de la descripción, en la misma ventana. Queda guardado para los próximos stickers.",
        StickerAuthor.get(context))
    field.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_WORDS
    field.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun afterTextChanged(s: Editable?) { StickerAuthor.set(context, s?.toString() ?: "") }
    })
}

/**
 * Controles para escribir el texto y elegir dónde va, el tamaño y el color.
 * Cada opción es un botón que TalkBack lee como «marcado / no marcado». onChange se llama con cada cambio.
 */
fun LinearLayout.textControls(initial: StickerText?, onChange: (StickerText) -> Unit) {
    var cur = initial ?: StickerText("")
    val field = textField("Texto del sticker", "Se ve encima de la imagen durante todo el sticker. Dejalo vacío para no poner texto.", cur.text)
    field.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
        android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
    field.maxLines = 4
    field.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun afterTextChanged(s: Editable?) { cur = cur.copy(text = s?.toString() ?: ""); onChange(cur) }
    })

    fun <T : Enum<T>> group(title: String, values: Array<T>, label: (T) -> String, selected: () -> T, pick: (T) -> StickerText) {
        val ctx = context
        addView(android.widget.TextView(ctx).apply {
            text = title
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleMedium)
            setPadding(0, ctx.dp(16), 0, ctx.dp(4))
            importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })
        val buttons = ArrayList<Pair<T, MaterialButton>>()
        fun paint() = buttons.forEach { (v, b) ->
            val on = v == selected()
            b.isChecked = on
            b.text = (if (on) "✓ " else "") + label(v)
            b.contentDescription = "$title: ${label(v)}"
        }
        // Hasta 3 por fila; con 4 opciones, dos filas de 2 (para que el texto entre en el botón).
        val perRow = if (values.size > 3) 2 else values.size
        values.toList().chunked(perRow).forEach { chunk ->
            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            chunk.forEachIndexed { i, v ->
                val b = ctx.secondaryButton(label(v)) { cur = pick(v); paint(); onChange(cur) }.apply {
                    isCheckable = true
                    textSize = 16f
                    setPadding(ctx.dp(4), paddingTop, ctx.dp(4), paddingBottom)
                }
                buttons += v to b
                row.addView(b, LinearLayout.LayoutParams(0, WRAP, 1f).apply { if (i > 0) marginStart = ctx.dp(6) })
            }
            addView(row, LinearLayout.LayoutParams(MATCH, WRAP))
        }
        paint()
    }
    group("Dónde va", StickerText.Position.values(), { it.label }, { cur.position }) { cur.copy(position = it) }
    group("Tamaño de la letra", StickerText.Size.values(), { it.label }, { cur.size }) { cur.copy(size = it) }
    group("Color", StickerText.Color.values(), { it.label }, { cur.color }) { cur.copy(color = it) }
}
