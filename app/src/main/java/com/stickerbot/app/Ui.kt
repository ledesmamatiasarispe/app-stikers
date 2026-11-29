package com.stickerbot.app

import android.app.Activity
import android.content.Context
import android.graphics.Typeface
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.google.android.material.R as M

/* Piezas de interfaz reutilizables: grandes, claras y bien leídas por TalkBack. */

fun Context.dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

fun Context.themeColor(attr: Int): Int {
    val tv = TypedValue()
    theme.resolveAttribute(attr, tv, true)
    return tv.data
}

val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

fun Context.column(): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(dp(20), dp(16), dp(20), dp(32))
}

/**
 * Pone la barra de título arriba y [body] debajo, respetando la barra de estado
 * y la de navegación (Android dibuja la app hasta los bordes).
 */
fun AppCompatActivity.withToolbar(body: View, back: Boolean): LinearLayout {
    val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    val bar = MaterialToolbar(this).apply {
        setBackgroundColor(themeColor(M.attr.colorSurfaceContainer))
    }
    root.addView(bar, LinearLayout.LayoutParams(MATCH, WRAP))
    root.addView(body, LinearLayout.LayoutParams(MATCH, 0, 1f))
    ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
        val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
        v.setPadding(b.left, 0, b.right, b.bottom)
        bar.setPadding(0, b.top, 0, 0)
        WindowInsetsCompat.CONSUMED
    }
    setContentView(root)
    setSupportActionBar(bar)
    supportActionBar?.setDisplayHomeAsUpEnabled(back)
    return root
}

/** Pantalla con contenido desplazable. */
fun AppCompatActivity.scrollPage(back: Boolean = false): LinearLayout {
    val col = column()
    withToolbar(ScrollView(this).apply { addView(col); isFillViewport = true }, back)
    return col
}

fun LinearLayout.space(h: Int = 12) = View(context).also {
    addView(it, LinearLayout.LayoutParams(MATCH, context.dp(h)))
}

fun LinearLayout.title(text: String): TextView = TextView(context).apply {
    this.text = text
    setTextAppearance(M.style.TextAppearance_Material3_HeadlineMedium)
    isAccessibilityHeading = true
    setPadding(0, context.dp(8), 0, context.dp(8))
}.also { addView(it) }

fun LinearLayout.subtitle(text: String): TextView = TextView(context).apply {
    this.text = text
    setTextAppearance(M.style.TextAppearance_Material3_TitleLarge)
    isAccessibilityHeading = true
    setPadding(0, context.dp(16), 0, context.dp(6))
}.also { addView(it) }

fun LinearLayout.body(text: String, muted: Boolean = false): TextView = TextView(context).apply {
    this.text = text
    setTextAppearance(M.style.TextAppearance_Material3_BodyLarge)
    if (muted) setTextColor(context.themeColor(M.attr.colorOnSurfaceVariant))
    setPadding(0, context.dp(4), 0, context.dp(4))
}.also { addView(it) }

/** Texto que TalkBack lee solo cuando cambia. */
fun LinearLayout.live(text: String = ""): TextView = body(text).apply {
    accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
}

private fun Context.bigButton(style: Int, text: String, onClick: () -> Unit) =
    MaterialButton(this, null, style).apply {
        this.text = text
        isAllCaps = false
        textSize = 18f
        minHeight = dp(60)
        cornerRadius = dp(16)
        setOnClickListener { onClick() }
    }

/** Botón principal (relleno). */
fun LinearLayout.primary(text: String, onClick: () -> Unit): MaterialButton =
    context.bigButton(M.attr.materialButtonStyle, text, onClick).also {
        addView(it, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = context.dp(8) })
    }

/** Botón secundario (con borde). */
fun LinearLayout.secondary(text: String, onClick: () -> Unit): MaterialButton =
    context.bigButton(M.attr.materialButtonOutlinedStyle, text, onClick).also {
        addView(it, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = context.dp(8) })
    }

fun Context.primaryButton(text: String, onClick: () -> Unit) = bigButton(M.attr.materialButtonStyle, text, onClick)
fun Context.secondaryButton(text: String, onClick: () -> Unit) = bigButton(M.attr.materialButtonOutlinedStyle, text, onClick)

/**
 * Tarjeta de opción: emoji grande + título + explicación. Si [selected] no es null,
 * se comporta como opción a elegir (TalkBack dice "marcado / no marcado").
 */
fun LinearLayout.choiceCard(
    emoji: String, titleText: String, detail: String?,
    selected: Boolean? = null, image: ImageView? = null, onClick: () -> Unit,
): MaterialCardView {
    val ctx = context
    val card = MaterialCardView(ctx).apply {
        radius = ctx.dp(20).toFloat()
        cardElevation = 0f
        strokeWidth = ctx.dp(if (selected == true) 3 else 1)
        strokeColor = ctx.themeColor(if (selected == true) android.R.attr.colorPrimary else M.attr.colorOutlineVariant)
        if (selected == true) setCardBackgroundColor(ctx.themeColor(M.attr.colorPrimaryContainer))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
        contentDescription = listOfNotNull(titleText, detail).joinToString(". ")
        if (selected != null) {
            // La tarjeta sabe decirle a TalkBack "marcado / no marcado"
            isCheckable = true
            isChecked = selected
            setCardForegroundColor(android.content.res.ColorStateList.valueOf(android.graphics.Color.TRANSPARENT))
        }
    }
    val row = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(ctx.dp(16), ctx.dp(16), ctx.dp(16), ctx.dp(16))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }
    if (image != null) {
        row.addView(image, LinearLayout.LayoutParams(ctx.dp(72), ctx.dp(72)).apply { marginEnd = ctx.dp(16) })
    } else if (emoji.isNotEmpty()) {
        row.addView(TextView(ctx).apply { text = emoji; textSize = 34f },
            LinearLayout.LayoutParams(WRAP, WRAP).apply { marginEnd = ctx.dp(16) })
    }
    val texts = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    texts.addView(TextView(ctx).apply {
        text = titleText
        setTextAppearance(M.style.TextAppearance_Material3_TitleMedium)
        setTypeface(typeface, Typeface.BOLD)
        if (selected == true) setTextColor(ctx.themeColor(M.attr.colorOnPrimaryContainer))
    })
    if (detail != null) texts.addView(TextView(ctx).apply {
        text = detail
        setTextAppearance(M.style.TextAppearance_Material3_BodyMedium)
        setTextColor(ctx.themeColor(if (selected == true) M.attr.colorOnPrimaryContainer else M.attr.colorOnSurfaceVariant))
    })
    row.addView(texts, LinearLayout.LayoutParams(0, WRAP, 1f))
    card.addView(row)
    addView(card, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = ctx.dp(10) })
    return card
}

/** Recuadro de aviso / consejo. */
fun LinearLayout.tip(emoji: String, text: String): MaterialCardView {
    val ctx = context
    val card = MaterialCardView(ctx).apply {
        radius = ctx.dp(16).toFloat()
        cardElevation = 0f
        strokeWidth = 0
        setCardBackgroundColor(ctx.themeColor(M.attr.colorSecondaryContainer))
    }
    card.addView(TextView(ctx).apply {
        this.text = "$emoji  $text"
        setTextAppearance(M.style.TextAppearance_Material3_BodyLarge)
        setTextColor(ctx.themeColor(M.attr.colorOnSecondaryContainer))
        setPadding(ctx.dp(16), ctx.dp(14), ctx.dp(16), ctx.dp(14))
    })
    addView(card, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = ctx.dp(10) })
    return card
}

/** Campo de texto con borde, etiqueta y ayuda. */
fun LinearLayout.textField(label: String, helper: String?, value: String = ""): EditText {
    val ctx = context
    val layout = TextInputLayout(ctx, null, M.attr.textInputOutlinedStyle).apply {
        hint = label
        if (helper != null) helperText = helper
    }
    val edit = TextInputEditText(layout.context).apply {
        setText(value)
        textSize = 18f
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
    }
    layout.addView(edit)
    addView(layout, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = ctx.dp(12) })
    return edit
}

/**
 * Selector con botones − y +, para no tener que escribir números.
 * TalkBack lee el valor cada vez que cambia.
 */
class Stepper(
    parent: LinearLayout, private val label: String,
    private val lessText: String, private val moreText: String,
    private val format: (Long) -> String,
    var value: Long, var min: Long, var max: Long, private val step: Long,
    /** Si no es 0, agrega una fila con − y + de este paso (por ejemplo 5 segundos), para recorrer rápido. */
    private val bigStep: Long = 0,
    private val onChange: (Long) -> Unit,
) {
    private var bigLess: MaterialButton? = null
    private var bigMore: MaterialButton? = null

    private val valueView: TextView
    private val less: MaterialButton
    private val more: MaterialButton

    init {
        val ctx = parent.context
        parent.addView(TextView(ctx).apply {
            text = label
            setTextAppearance(M.style.TextAppearance_Material3_TitleMedium)
            setPadding(0, ctx.dp(16), 0, ctx.dp(4))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        less = ctx.secondaryButton("−") { set(value - step) }.apply {
            textSize = 28f; contentDescription = lessText
        }
        more = ctx.secondaryButton("+") { set(value + step) }.apply {
            textSize = 28f; contentDescription = moreText
        }
        valueView = TextView(ctx).apply {
            gravity = Gravity.CENTER
            setTextAppearance(M.style.TextAppearance_Material3_HeadlineSmall)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        row.addView(less, LinearLayout.LayoutParams(ctx.dp(80), WRAP))
        row.addView(valueView, LinearLayout.LayoutParams(0, WRAP, 1f))
        row.addView(more, LinearLayout.LayoutParams(ctx.dp(80), WRAP))
        parent.addView(row, LinearLayout.LayoutParams(MATCH, WRAP))
        if (bigStep > 0) {
            val big = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val n = secondsText(bigStep)
            val short = (bigStep / 1000).toString()
            bigLess = ctx.secondaryButton("−$short s") { set(value - bigStep) }.apply { contentDescription = "$n menos" }
            bigMore = ctx.secondaryButton("+$short s") { set(value + bigStep) }.apply { contentDescription = "$n más" }
            big.addView(bigLess, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginEnd = ctx.dp(8) })
            big.addView(bigMore, LinearLayout.LayoutParams(0, WRAP, 1f))
            parent.addView(big, LinearLayout.LayoutParams(MATCH, WRAP))
        }
        refresh()
    }

    fun set(v: Long) {
        value = v.coerceIn(min, max)
        refresh()
        onChange(value)
    }

    fun refresh() {
        value = value.coerceIn(min, max)
        valueView.text = format(value)
        valueView.contentDescription = "$label: ${format(value)}"
        less.isEnabled = value > min
        more.isEnabled = value < max
        // Los botones grandes solo se ven si hay recorrido para usarlos.
        val roomy = max - min > bigStep * 2
        bigLess?.let { it.visibility = if (roomy) View.VISIBLE else View.GONE; it.isEnabled = value > min }
        bigMore?.let { it.visibility = if (roomy) View.VISIBLE else View.GONE; it.isEnabled = value < max }
    }
}

/** "1 segundo", "3 segundos", "2,5 segundos" (redondeado a la décima). */
fun secondsText(ms: Long): String {
    val tenths = Math.round(ms / 100.0)
    val t = if (tenths % 10 == 0L) "${tenths / 10}" else "${tenths / 10},${tenths % 10}"
    return if (tenths == 10L) "1 segundo" else "$t segundos"
}

// --- diálogos ---

fun Activity.ask(title: String, hint: String, initial: String, ok: (String) -> Unit) {
    val box = column()
    val input = box.textField(hint, null, initial)
    MaterialAlertDialogBuilder(this).setTitle(title).setView(box)
        .setPositiveButton("Aceptar") { _, _ -> ok(input.text.toString().trim()) }
        .setNegativeButton("Cancelar", null).show()
}

fun Activity.confirm(title: String, yes: String, ok: () -> Unit) {
    MaterialAlertDialogBuilder(this).setTitle(title)
        .setPositiveButton(yes) { _, _ -> ok() }
        .setNegativeButton("Cancelar", null).show()
}

fun Activity.message(text: String, onClose: (() -> Unit)? = null) {
    MaterialAlertDialogBuilder(this).setMessage(text).setPositiveButton("Aceptar", null)
        .setOnDismissListener { onClose?.invoke() }.show()
}


// --- menú colorido ---

/** Cabecera con degradé: emoji grande, título y subtítulo. */
fun LinearLayout.colorHeader(emoji: String, titleText: String, subtitleText: String, from: Int, to: Int): View {
    val ctx = context
    val box = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(ctx.dp(20), ctx.dp(22), ctx.dp(20), ctx.dp(22))
        background = android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.TL_BR, intArrayOf(from, to)
        ).apply { cornerRadius = ctx.dp(28).toFloat() }
    }
    box.addView(TextView(ctx).apply { text = emoji; textSize = 44f; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO },
        LinearLayout.LayoutParams(WRAP, WRAP).apply { marginEnd = ctx.dp(16) })
    val texts = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    texts.addView(TextView(ctx).apply {
        text = titleText
        setTextAppearance(M.style.TextAppearance_Material3_HeadlineMedium)
        setTextColor(android.graphics.Color.WHITE)
        setTypeface(typeface, Typeface.BOLD)
        isAccessibilityHeading = true
    })
    texts.addView(TextView(ctx).apply {
        text = subtitleText
        setTextAppearance(M.style.TextAppearance_Material3_BodyLarge)
        setTextColor(android.graphics.Color.WHITE)
    })
    box.addView(texts, LinearLayout.LayoutParams(0, WRAP, 1f))
    addView(box, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = ctx.dp(8) })
    return box
}

/** Etiqueta de estado con color (texto blanco). TalkBack la lee cuando cambia. */
fun LinearLayout.statusPill(): TextView = TextView(context).apply {
    setTextAppearance(M.style.TextAppearance_Material3_TitleMedium)
    setTextColor(android.graphics.Color.WHITE)
    setPadding(context.dp(16), context.dp(10), context.dp(16), context.dp(10))
    accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
}.also { addView(it, LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = context.dp(14) }) }

fun TextView.setPill(text: String, color: Int) {
    this.text = text
    background = android.graphics.drawable.GradientDrawable().apply {
        setColor(color); cornerRadius = context.dp(50).toFloat()
    }
}

/** Tarjeta de menú de color lleno: emoji en un círculo claro, título y explicación en blanco. */
fun LinearLayout.colorCard(emoji: String, titleText: String, detail: String?, color: Int, onClick: () -> Unit): MaterialCardView {
    val ctx = context
    val card = MaterialCardView(ctx).apply {
        radius = ctx.dp(24).toFloat()
        cardElevation = ctx.dp(3).toFloat()
        strokeWidth = 0
        setCardBackgroundColor(color)
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
        contentDescription = listOfNotNull(titleText, detail).joinToString(". ")
    }
    val row = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(ctx.dp(16), ctx.dp(18), ctx.dp(16), ctx.dp(18))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }
    row.addView(TextView(ctx).apply {
        text = emoji; textSize = 30f; gravity = Gravity.CENTER
        background = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(0x33FFFFFF)
        }
    }, LinearLayout.LayoutParams(ctx.dp(64), ctx.dp(64)).apply { marginEnd = ctx.dp(16) })
    val texts = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    texts.addView(TextView(ctx).apply {
        text = titleText
        setTextAppearance(M.style.TextAppearance_Material3_TitleLarge)
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(android.graphics.Color.WHITE)
    })
    if (detail != null) texts.addView(TextView(ctx).apply {
        text = detail
        setTextAppearance(M.style.TextAppearance_Material3_BodyMedium)
        setTextColor(0xF2FFFFFF.toInt())
    })
    row.addView(texts, LinearLayout.LayoutParams(0, WRAP, 1f))
    row.addView(TextView(ctx).apply { text = "›"; textSize = 34f; setTextColor(android.graphics.Color.WHITE) },
        LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = ctx.dp(8) })
    card.addView(row)
    addView(card, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = ctx.dp(12) })
    return card
}

object Palette {
    const val VERDE = 0xFF17784A.toInt()
    const val VIOLETA = 0xFF6A3FB5.toInt()
    const val AZUL = 0xFF1565C0.toInt()
    const val NARANJA = 0xFFB93C0B.toInt()
    const val GRIS = 0xFF455A64.toInt()
    const val ROJO = 0xFFB3261E.toInt()
    const val AMBAR = 0xFF8A5A00.toInt()
    const val CABECERA_1 = 0xFF0F6E46.toInt()
    const val CABECERA_2 = 0xFF5B2FA8.toInt()
    const val ROSA = 0xFFAD1457.toInt()
    const val TURQUESA = 0xFF00695C.toInt()
}
