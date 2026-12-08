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
    }

    /** Monta só os controles que a câmera em uso suporta, com as faixas dela. */
    fun show(caps: CameraCaps, fps: Int) {
        column.removeAllViews()

        choice("Balanço de branco", listOf(
            "Automático" to 1, "Incandescente" to 2, "Fluorescente" to 3, "Fluorescente quente" to 4,
            "Luz do dia" to 5, "Nublado" to 6, "Crepúsculo" to 7, "Sombra" to 8,
        ).filter { it.second in caps.awbModes }, settings.whiteBalance) { settings.whiteBalance = it }
        if (caps.awbLock) toggle("Travar branco", settings.lockWhiteBalance) { settings.lockWhiteBalance = it }

        if (caps.manualSensor) {
            choice("Exposição", listOf("Automática" to 0, "Manual" to 1), if (settings.manualExposure) 1 else 0) {
                settings.manualExposure = it == 1
            }
        }
        // Passos de 1/3 EV até ±3, limitados à faixa da câmera.
        val evLimit = (minOf(3f, caps.evRange.upper * caps.evStep) * 3).toInt()
        if (evLimit > 0) {
            choice("Compensação (automática)", (-evLimit..evLimit).map { "%+.1f EV".format(it / 3f) to it * 2 },
                settings.evSixths) { settings.evSixths = it }
        }
        if (caps.aeLock) toggle("Travar exposição", settings.lockExposure) { settings.lockExposure = it }
        val exposure = caps.exposureRange
        val iso = caps.isoRange
        if (caps.manualSensor && exposure != null && iso != null) {
            val shutters = listOf(30, 50, 60, 100, 120, 250, 500, 1000, 2000)
                .filter { it >= fps && exposure.contains(1_000_000_000L / it) }
            choice("Obturador (manual)", shutters.map { "1/$it" to it }, settings.shutter) { settings.shutter = it }
            val isos = listOf(50, 100, 200, 400, 800, 1600, 3200, 6400, 12800).filter { iso.contains(it) }
            choice("ISO (manual)", isos.map { "$it" to it }, settings.iso) { settings.iso = it }
        }

        if (caps.canManualFocus) {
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
        }

        choice("Anti-cintilação", listOf("60 Hz" to 2, "50 Hz" to 1, "Automática" to 3, "Desligada" to 0)
            .filter { it.second in caps.antiFlicker }, settings.antiFlicker) { settings.antiFlicker = it }
        if (caps.ois) {
            toggle("Estabilização óptica", settings.opticalStabilization) { settings.opticalStabilization = it }
        }
        if (caps.flash) toggle("Lanterna", settings.torch) { settings.torch = it }
    }

    private fun label(text: String) {
        column.addView(TextView(context).apply {
            this.text = text
            setTextColor(Color.LTGRAY)
            setPadding(0, 16, 0, 0)
        })
    }

    private fun choice(title: String, options: List<Pair<String, Int>>, current: Int, set: (Int) -> Unit) {
        if (options.isEmpty()) return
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
