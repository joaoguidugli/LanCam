package br.pontecam

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView

/** Painel lateral com os controles de imagem; cada mudança vale na hora. */
class ImagePanel(
    context: Context,
    private val settings: ImageSettings,
    private val onChange: () -> Unit,
) : ScrollView(context) {

    private val column = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(32, 24, 32, 24)
    }

    init {
        background = Ui.rounded(context, Ui.PANEL)
        addView(column)
    }

    /** Desenha a lista de [imageControls] para a câmera em uso. */
    fun show(caps: CameraCaps, fps: Int) {
        column.removeAllViews()
        imageControls(settings, caps, fps).forEach { control ->
            when (control) {
                is Control.Section -> section(control.title)
                is Control.Note -> label(control.text)
                is Control.Choice -> choice(control) { if (control.rebuild) post { show(caps, fps) } }
                is Control.Toggle -> toggle(control)
                is Control.Slider -> slider(control)
            }
        }
    }

    private fun slider(control: Control.Slider) {
        label(control.title)
        column.addView(SeekBar(context).apply {
            max = 100
            progress = control.value
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    control.set(value)
                    onChange()
                }
                override fun onStartTrackingTouch(bar: SeekBar) = Unit
                override fun onStopTrackingTouch(bar: SeekBar) = Unit
            })
        })
    }

    private fun section(title: String) {
        column.addView(TextView(context).apply {
            text = title
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(0, Ui.dp(context, 18), 0, 0)
        })
    }

    private fun label(text: String) {
        column.addView(Ui.caption(context, text))
    }

    private fun choice(control: Control.Choice, after: () -> Unit) {
        control.title?.let(::label)
        val options = control.options
        var selected = options.indexOfFirst { it.second == control.value }.coerceAtLeast(0)
        column.addView(Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, options.map { it.first })
            setSelection(selected)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) {
                    if (position == selected) return
                    selected = position
                    control.set(options[position].second)
                    onChange()
                    after()
                }
                override fun onNothingSelected(parent: AdapterView<*>) = Unit
            }
        })
    }

    private fun toggle(control: Control.Toggle) {
        column.addView(CheckBox(context).apply {
            text = control.title
            setTextColor(Color.WHITE)
            isChecked = control.value
            setOnCheckedChangeListener { _, checked ->
                control.set(checked)
                onChange()
            }
        })
    }
}
