package br.pontecam

import android.content.SharedPreferences
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CameraMetadata
import android.os.Build
import android.util.Range
import kotlin.math.roundToInt

/**
 * Controles de imagem. Guardam a vontade de quem usa; cada câmera aplica só o que suporta,
 * dentro das faixas dela ([CameraCaps]). O zoom não mora aqui: só existem as lentes sem perda.
 */
data class ImageSettings(
    var whiteBalance: Int = CameraMetadata.CONTROL_AWB_MODE_AUTO,
    var lockWhiteBalance: Boolean = false,
    var exposureMode: Int = EXPOSURE_AUTO,
    var evSixths: Int = 0,          // compensação em sextos de EV, convertida ao passo da câmera
    var lockExposure: Boolean = false,
    var shutter: Int = 60,          // 1/shutter segundo
    var iso: Int = 400,
    var manualFocus: Boolean = false,
    var focus: Int = 10,            // 0 = infinito, 100 = o mais perto que a lente foca
    var antiFlicker: Int = CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_60HZ,
    var opticalStabilization: Boolean = true,
    var torch: Boolean = false,
) {
    /**
     * Define sempre as chaves suportadas, para que desligar uma opção volte ao automático.
     * [semi] traz a exposição e o ISO calculados nos modos semiautomáticos ([SemiAuto]).
     * [settled] diz se a câmera já teve tempo de acertar branco e exposição; travar antes disso
     * congelaria a cor e o brilho errados.
     */
    fun applyTo(
        request: CaptureRequest.Builder, fps: Int, caps: CameraCaps, semi: Pair<Long, Int>?, settled: Boolean,
    ) = with(request) {
        if (whiteBalance in caps.awbModes) set(CaptureRequest.CONTROL_AWB_MODE, whiteBalance)
        else set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
        if (caps.awbLock) set(CaptureRequest.CONTROL_AWB_LOCK, settled && lockWhiteBalance)
        set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(fps, fps))
        if (antiFlicker in caps.antiFlicker) set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, antiFlicker)

        val exposureRange = caps.exposureRange
        val isoRange = caps.isoRange
        // A câmera faz o semiautomático? Então ela cuida; senão valem os números de [semi].
        val native = nativePriority(caps)
        if (caps.hasPriorityModes && Build.VERSION.SDK_INT >= 36) {
            set(CaptureRequest.CONTROL_AE_PRIORITY_MODE, native)
        }
        val fixed = if (exposureMode == EXPOSURE_MANUAL) 1_000_000_000L / shutter to iso else semi
        if (native != CameraMetadata.CONTROL_AE_PRIORITY_MODE_OFF) {
            set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            if (exposureMode == EXPOSURE_SHUTTER) {
                exposureRange?.let { set(CaptureRequest.SENSOR_EXPOSURE_TIME, it.clamp(1_000_000_000L / shutter)) }
            } else {
                isoRange?.let { set(CaptureRequest.SENSOR_SENSITIVITY, it.clamp(iso)) }
            }
            if (caps.evStep > 0f) {
                set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                    caps.evRange.clamp((evSixths / 6f / caps.evStep).roundToInt()))
            }
            if (caps.aeLock) set(CaptureRequest.CONTROL_AE_LOCK, false)
        } else if (exposureMode != EXPOSURE_AUTO && fixed != null &&
            caps.manualSensor && exposureRange != null && isoRange != null
        ) {
            set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureRange.clamp(fixed.first))
            set(CaptureRequest.SENSOR_SENSITIVITY, isoRange.clamp(fixed.second))
            set(CaptureRequest.SENSOR_FRAME_DURATION, 1_000_000_000L / fps)
        } else {
            // Nos semiautomáticos este é o instante de calibração: sem compensação nem trava.
            val auto = exposureMode == EXPOSURE_AUTO
            set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            if (caps.evStep > 0f) {
                set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                    caps.evRange.clamp(((if (auto) evSixths else 0) / 6f / caps.evStep).roundToInt()))
            }
            if (caps.aeLock) set(CaptureRequest.CONTROL_AE_LOCK, settled && auto && lockExposure)
        }

        if (manualFocus && caps.canManualFocus) {
            set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            set(CaptureRequest.LENS_FOCUS_DISTANCE, focus / 100f * caps.minFocus)
        } else if (CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO in caps.afModes) {
            set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        }

        if (caps.ois) {
            set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                if (opticalStabilization) CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF,
            )
        }
        if (caps.flash) {
            set(
                CaptureRequest.FLASH_MODE,
                if (torch) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF,
            )
        }
    }

    /** Modo de prioridade a pedir à câmera para o modo escolhido, ou "desligado" se ela não tiver. */
    fun nativePriority(caps: CameraCaps) = when {
        exposureMode == EXPOSURE_SHUTTER && caps.nativeShutterPriority ->
            CameraMetadata.CONTROL_AE_PRIORITY_MODE_SENSOR_EXPOSURE_TIME_PRIORITY
        exposureMode == EXPOSURE_ISO && caps.nativeIsoPriority ->
            CameraMetadata.CONTROL_AE_PRIORITY_MODE_SENSOR_SENSITIVITY_PRIORITY
        else -> CameraMetadata.CONTROL_AE_PRIORITY_MODE_OFF
    }

    fun save(prefs: SharedPreferences) {
        prefs.edit()
            .putInt("wb", whiteBalance)
            .putInt("exposureMode", exposureMode).putInt("ev", evSixths)
            .putInt("shutter", shutter).putInt("iso", iso)
            .putBoolean("manualFocus", manualFocus).putInt("focus", focus)
            .putInt("antiFlicker", antiFlicker).putBoolean("ois", opticalStabilization)
            .apply()
    }

    companion object {
        const val EXPOSURE_AUTO = 0
        const val EXPOSURE_MANUAL = 1
        const val EXPOSURE_SHUTTER = 2   // obturador fixo, ISO automático
        const val EXPOSURE_ISO = 3       // ISO fixo, obturador automático

        // Lanterna e travas não são restauradas: a lanterna acenderia sozinha, e uma trava
        // congelaria o brilho e a cor do que a câmera visse ao abrir.
        fun load(p: SharedPreferences) = ImageSettings().apply {
            whiteBalance = p.getInt("wb", whiteBalance)
            exposureMode = p.getInt("exposureMode",
                if (p.getBoolean("manualExposure", false)) EXPOSURE_MANUAL else EXPOSURE_AUTO)
            evSixths = p.getInt("ev", 0)
            shutter = p.getInt("shutter", shutter)
            iso = p.getInt("iso", iso)
            manualFocus = p.getBoolean("manualFocus", false)
            focus = p.getInt("focus", focus)
            antiFlicker = p.getInt("antiFlicker", antiFlicker)
            opticalStabilization = p.getBoolean("ois", true)
        }
    }
}
