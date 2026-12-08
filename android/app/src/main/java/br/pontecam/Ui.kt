package br.pontecam

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView

/** Peças visuais do app: só componentes nativos, sem animação. */
object Ui {
    const val PANEL = 0xE6121316.toInt()
    const val BUTTON = 0x99202226.toInt()
    const val SELECTED = 0xFFE8E9EC.toInt()
    const val MUTED = 0xFFA7AAB2.toInt()
    const val HINT = 0xFF6B6E75.toInt()
    private const val TRACK = 0xFF2A2C31.toInt()

    // Vermelho e verde ficam reservados para o tally.
    const val WARNING = 0xFFFFB300.toInt()
    const val TALLY_PROGRAM = 0xFFE5332A.toInt()
    const val TALLY_PREVIEW = 0xFF22C55E.toInt()

    fun dp(context: Context, value: Int) = (value * context.resources.displayMetrics.density).toInt()

    fun rounded(context: Context, color: Int, radius: Int = 14) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(context, radius).toFloat()
    }

    /** Botão quadrado: ícone em cima, nome embaixo. */
    fun tile(context: Context, icon: Int, label: String, onClick: () -> Unit) = TextView(context).apply {
        text = label
        textSize = 11f
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        setCompoundDrawablesWithIntrinsicBounds(0, icon, 0, 0)
        compoundDrawablePadding = dp(context, 2)
        setPadding(0, dp(context, 9), 0, dp(context, 7))
        width = dp(context, 68)
        background = rounded(context, BUTTON)
        isClickable = true
        setOnClickListener { onClick() }
    }

    /** Marca um botão como ligado, invertendo as cores. */
    fun setSelected(view: TextView, selected: Boolean) {
        val color = if (selected) Color.BLACK else Color.WHITE
        view.setTextColor(color)
        view.compoundDrawables.forEach { it?.mutate()?.setTint(color) }
        view.background = rounded(view.context, if (selected) SELECTED else BUTTON)
    }

    /** Seletor em pílula: uma opção de cada vez, a escolhida preenchida. */
    fun pillToggle(context: Context, labels: List<String>, selected: Int, onSelect: (Int) -> Unit): LinearLayout {
        val group = LinearLayout(context)
        val inset = dp(context, 3)
        group.setPadding(inset, inset, inset, inset)
        group.background = rounded(context, TRACK, 24)
        var current = selected
        val options = labels.map { label ->
            TextView(context).apply {
                text = label
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(0, dp(context, 9), 0, dp(context, 9))
                isClickable = true
                group.addView(this, LinearLayout.LayoutParams(0, -2, 1f))
            }
        }
        fun paint() = options.forEachIndexed { index, option ->
            option.setTextColor(if (index == current) Color.BLACK else MUTED)
            option.background = if (index == current) rounded(context, SELECTED, 21) else null
            option.isSelected = index == current
        }
        options.forEachIndexed { index, option ->
            option.setOnClickListener {
                if (index == current) return@setOnClickListener
                current = index
                paint()
                onSelect(index)
            }
        }
        paint()
        return group
    }

    fun caption(context: Context, value: String) = TextView(context).apply {
        text = value
        textSize = 12f
        setTextColor(MUTED)
        setPadding(0, dp(context, 12), 0, 0)
    }
}
