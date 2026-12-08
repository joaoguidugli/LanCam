package br.pontecam

import android.hardware.camera2.CameraMetadata
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Os controles que existem agora, descritos num só lugar: a tela do celular ([ImagePanel]) e o painel
 * do OBS desenham a mesma lista, e um comando do PC só pode escolher o que está nela.
 */
sealed interface Control {
    data class Section(val title: String) : Control
    data class Note(val text: String) : Control

    /** [rebuild]: mudar este controle muda quais outros existem. */
    class Choice(
        val id: String, val title: String?, val options: List<Pair<String, Int>>, val value: Int,
        val rebuild: Boolean = false, val set: (Int) -> Unit,
    ) : Control

    class Toggle(val id: String, val title: String, val value: Boolean, val set: (Boolean) -> Unit) : Control

    /** De 0 a 100. */
    class Slider(val id: String, val title: String, val value: Int, val set: (Int) -> Unit) : Control
}

/** Só os controles que a câmera em uso suporta, com as faixas dela. */
fun imageControls(settings: ImageSettings, caps: CameraCaps, fps: Int): List<Control> = buildList {
    exposureControls(settings, caps, fps)

    add(Control.Section("Balanço de branco"))
    addChoice("whiteBalance", null, listOf(
        "Automático" to 1, "Incandescente" to 2, "Fluorescente" to 3, "Fluorescente quente" to 4,
        "Luz do dia" to 5, "Nublado" to 6, "Crepúsculo" to 7, "Sombra" to 8,
    ).filter { it.second in caps.awbModes }, settings.whiteBalance) { settings.whiteBalance = it }
    if (caps.awbLock) {
        add(Control.Toggle("lockWhiteBalance", "Travar branco", settings.lockWhiteBalance) {
            settings.lockWhiteBalance = it
        })
    }

    if (caps.canManualFocus) {
        add(Control.Section("Foco"))
        add(Control.Choice("focusMode", null, listOf("Automático (toque na imagem)" to 0, "Manual" to 1),
            if (settings.manualFocus) 1 else 0, rebuild = true) { settings.manualFocus = it == 1 })
        if (settings.manualFocus) {
            add(Control.Slider("focus", "Distância (longe → perto)", settings.focus) { settings.focus = it })
        }
    }

    if (caps.ois || caps.flash) add(Control.Section("Outros"))
    if (caps.ois) {
        add(Control.Toggle("ois", "Estabilização óptica", settings.opticalStabilization) {
            settings.opticalStabilization = it
        })
    }
    if (caps.flash) add(Control.Toggle("torch", "Lanterna", settings.torch) { settings.torch = it })
}

/** Só os controles que valem no modo escolhido. */
private fun MutableList<Control>.exposureControls(settings: ImageSettings, caps: CameraCaps, fps: Int) {
    add(Control.Section("Exposição"))
    val exposure = caps.exposureRange
    val iso = caps.isoRange
    val canManual = caps.manualSensor && exposure != null && iso != null
    if (canManual) {
        add(Control.Choice("exposureMode", null, listOf(
            "Automática" to ImageSettings.EXPOSURE_AUTO,
            "Obturador fixo (ISO auto)" to ImageSettings.EXPOSURE_SHUTTER,
            "ISO fixo (obturador auto)" to ImageSettings.EXPOSURE_ISO,
            "Manual (os dois)" to ImageSettings.EXPOSURE_MANUAL,
        ), settings.exposureMode, rebuild = true) { settings.exposureMode = it })
    }
    val mode = if (canManual) settings.exposureMode else ImageSettings.EXPOSURE_AUTO
    val native = settings.nativePriority(caps) != CameraMetadata.CONTROL_AE_PRIORITY_MODE_OFF
    val who = if (native) "a câmera" else "o app"
    add(Control.Note(when (mode) {
        ImageSettings.EXPOSURE_SHUTTER -> "Você escolhe o obturador; $who ajusta o ISO."
        ImageSettings.EXPOSURE_ISO -> "Você escolhe o ISO; $who ajusta o obturador. Sob lâmpadas, pode cintilar."
        ImageSettings.EXPOSURE_MANUAL -> "Você escolhe os dois; o brilho não se ajusta sozinho."
        else -> "A câmera escolhe obturador e ISO."
    }))

    if (exposure != null && (mode == ImageSettings.EXPOSURE_SHUTTER || mode == ImageSettings.EXPOSURE_MANUAL)) {
        val shutters = listOf(30, 50, 60, 100, 120, 250, 500, 1000, 2000)
            .filter { it >= fps && exposure.contains(1_000_000_000L / it) }
        addChoice("shutter", "Obturador", shutters.map { "1/$it" to it }, settings.shutter) { settings.shutter = it }
    }
    if (iso != null && (mode == ImageSettings.EXPOSURE_ISO || mode == ImageSettings.EXPOSURE_MANUAL)) {
        val isos = listOf(50, 100, 200, 400, 800, 1600, 3200, 6400, 12800).filter { iso.contains(it) }
        addChoice("iso", "ISO", isos.map { "$it" to it }, settings.iso) { settings.iso = it }
    }
    if (mode != ImageSettings.EXPOSURE_MANUAL) {
        // Passos de 1/3 EV até ±3, limitados à faixa da câmera.
        val evLimit = (minOf(3f, caps.evRange.upper * caps.evStep) * 3).toInt()
        if (evLimit > 0) {
            addChoice("ev", "Mais claro ou mais escuro",
                (-evLimit..evLimit).map { String.format(Locale.getDefault(), "%+.1f EV", it / 3f) to it * 2 },
                settings.evSixths) { settings.evSixths = it }
        }
    }
    if (mode == ImageSettings.EXPOSURE_AUTO && caps.aeLock) {
        add(Control.Toggle("lockExposure", "Travar exposição", settings.lockExposure) { settings.lockExposure = it })
    }
    // Só vale quando é a câmera que escolhe o obturador.
    if (mode == ImageSettings.EXPOSURE_AUTO || (mode == ImageSettings.EXPOSURE_ISO && native)) {
        addChoice("antiFlicker", "Anti-cintilação",
            listOf("60 Hz" to 2, "50 Hz" to 1, "Automática" to 3, "Desligada" to 0)
                .filter { it.second in caps.antiFlicker }, settings.antiFlicker) { settings.antiFlicker = it }
    }
}

private fun MutableList<Control>.addChoice(
    id: String, title: String?, options: List<Pair<String, Int>>, value: Int, set: (Int) -> Unit,
) {
    if (options.isNotEmpty()) add(Control.Choice(id, title, options, value, set = set))
}

/** A lista como o painel do OBS a recebe. */
fun List<Control>.toJson(): JSONArray = JSONArray().also { array ->
    forEach { control ->
        array.put(when (control) {
            is Control.Section -> JSONObject().put("tipo", "secao").put("titulo", control.title)
            is Control.Note -> JSONObject().put("tipo", "nota").put("titulo", control.text)
            is Control.Choice -> JSONObject().put("tipo", "escolha").put("id", control.id)
                .put("titulo", control.title ?: "").put("valor", control.value)
                .put("opcoes", JSONArray(control.options.map { JSONObject().put("t", it.first).put("v", it.second) }))
            is Control.Toggle -> JSONObject().put("tipo", "chave").put("id", control.id)
                .put("titulo", control.title).put("valor", control.value)
            is Control.Slider -> JSONObject().put("tipo", "faixa").put("id", control.id)
                .put("titulo", control.title).put("valor", control.value)
        })
    }
}

/** Comando do PC: `{"id": "iso", "valor": 400}`. Devolve falso se não couber na lista atual. */
fun List<Control>.applyCommand(command: JSONObject): Boolean {
    val id = command.optString("id")
    for (control in this) {
        when {
            control is Control.Choice && control.id == id -> {
                val value = command.optInt("valor", Int.MIN_VALUE)
                if (control.options.none { it.second == value }) return false
                control.set(value)
            }
            control is Control.Toggle && control.id == id -> {
                val value = command.opt("valor") as? Boolean ?: return false
                control.set(value)
            }
            control is Control.Slider && control.id == id -> {
                val value = command.optInt("valor", -1)
                if (value !in 0..100) return false
                control.set(value)
            }
            else -> continue
        }
        return true
    }
    return false
}
