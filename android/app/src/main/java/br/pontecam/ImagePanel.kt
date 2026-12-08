package br.pontecam

import android.content.Context
import android.graphics.Color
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
        setBackgroundColor(0xCC000000.toInt())
        addView(column)

        choice("Balanço de branco", listOf(
            "Automático" to 1, "Incandescente" to 2, "Fluorescente" to 3, "Fluorescente quente" to 4,
            "Luz do dia" to 5, "Nublado" to 6, "Crepúsculo" to 7, "Sombra" to 8,
        ), settings.whiteBalance) { settings.whiteBalance = it }
        toggle("Travar branco", settings.lockWhiteBalance) { settings.lockWhiteBalance = it }

        choice("Exposição", listOf("Automática" to 0, "Manual" to 1), if (settings.manualExposure) 1 else 0) {
            settings.manualExposure = it == 1
        }
        choice("Compensação (automática)", (-9..9).map { "%+.1f EV".format(it / 3f) to it * 2 }, settings.evSixths) {
            settings.evSixths = it
        }
        toggle("Travar exposição", settings.lockExposure) { settings.lockExposure = it }
        choice("Obturador (manual)", listOf(30, 50, 60, 100, 120, 250, 500, 1000).map { "1/$it" to it }, settings.shutter) {
            settings.shutter = it
        }
        choice("ISO (manual)", listOf(100, 200, 400, 800, 1600, 3200, 6400).map { "$it" to it }, settings.iso) {
            settings.iso = it
        }

        choice("Foco", listOf("Automático" to 0, "Manual" to 1), if (settings.manualFocus) 1 else 0) {
            settings.manualFocus = it == 1
        }
        label("Distância do foco manual (longe → perto)")
        column.addView(SeekBar(context).apply {
            max = 100
            progress = settings.focus
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    settings.focus = value
                    onChange()
                }
                override fun onStartTrackingTouch(bar: SeekBar) = Unit
                override fun onStopTrackingTouch(bar: SeekBar) = Unit
            })
        })

        choice("Anti-cintilação", listOf("60 Hz" to 2, "50 Hz" to 1, "Automática" to 3, "Desligada" to 0), settings.antiFlicker) {
            settings.antiFlicker = it
        }
        toggle("Estabilização óptica", settings.opticalStabilization) { settings.opticalStabilization = it }
        toggle("Lanterna", settings.torch) { settings.torch = it }
    }

    private fun label(text: String) {
        column.addView(TextView(context).apply {
            this.text = text
            setTextColor(Color.LTGRAY)
            setPadding(0, 16, 0, 0)
        })
    }

    private fun choice(title: String, options: List<Pair<String, Int>>, current: Int, set: (Int) -> Unit) {
        label(title)
        var selected = options.indexOfFirst { it.second == current }.coerceAtLeast(0)
        column.addView(Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, options.map { it.first })
            setSelection(selected)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) {
                    if (position == selected) return
                    selected = position
                    set(options[position].second)
                    onChange()
                }
                override fun onNothingSelected(parent: AdapterView<*>) = Unit
            }
        })
    }

    private fun toggle(title: String, current: Boolean, set: (Boolean) -> Unit) {
        column.addView(CheckBox(context).apply {
            text = title
            setTextColor(Color.WHITE)
            isChecked = current
            setOnCheckedChangeListener { _, checked ->
                set(checked)
                onChange()
            }
        })
    }
}
