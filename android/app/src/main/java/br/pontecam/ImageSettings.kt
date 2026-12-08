package br.pontecam

import android.content.SharedPreferences
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CameraMetadata
import android.util.Range
import kotlin.math.roundToInt

/**
 * Controles de imagem. Guardam a vontade de quem usa; cada câmera aplica só o que suporta,
 * dentro das faixas dela ([CameraCaps]). O zoom não mora aqui: só existem as lentes sem perda.
 */
data class ImageSettings(
    var whiteBalance: Int = CameraMetadata.CONTROL_AWB_MODE_AUTO,
    var lockWhiteBalance: Boolean = false,
    var manualExposure: Boolean = false,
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
    /** Define sempre as chaves suportadas, para que desligar uma opção volte ao automático. */
    fun applyTo(request: CaptureRequest.Builder, fps: Int, caps: CameraCaps) = with(request) {
        if (whiteBalance in caps.awbModes) set(CaptureRequest.CONTROL_AWB_MODE, whiteBalance)
        else set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
        if (caps.awbLock) set(CaptureRequest.CONTROL_AWB_LOCK, lockWhiteBalance)
        set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(fps, fps))
        if (antiFlicker in caps.antiFlicker) set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, antiFlicker)

        val exposureRange = caps.exposureRange
        val isoRange = caps.isoRange
        if (manualExposure && caps.manualSensor && exposureRange != null && isoRange != null) {
            set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureRange.clamp(1_000_000_000L / shutter))
            set(CaptureRequest.SENSOR_SENSITIVITY, isoRange.clamp(iso))
            set(CaptureRequest.SENSOR_FRAME_DURATION, 1_000_000_000L / fps)
        } else {
            set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            if (caps.evStep > 0f) {
                set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                    caps.evRange.clamp((evSixths / 6f / caps.evStep).roundToInt()))
            }
            if (caps.aeLock) set(CaptureRequest.CONTROL_AE_LOCK, lockExposure)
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

    fun save(prefs: SharedPreferences) {
        prefs.edit()
            .putInt("wb", whiteBalance).putBoolean("wbLock", lockWhiteBalance)
            .putBoolean("manualExposure", manualExposure).putInt("ev", evSixths)
            .putBoolean("aeLock", lockExposure).putInt("shutter", shutter).putInt("iso", iso)
            .putBoolean("manualFocus", manualFocus).putInt("focus", focus)
            .putInt("antiFlicker", antiFlicker).putBoolean("ois", opticalStabilization)
            .apply()
    }

    companion object {
        // A lanterna não é restaurada, para não acender sozinha.
        fun load(p: SharedPreferences) = ImageSettings().apply {
            whiteBalance = p.getInt("wb", whiteBalance)
            lockWhiteBalance = p.getBoolean("wbLock", false)
            manualExposure = p.getBoolean("manualExposure", false)
            evSixths = p.getInt("ev", 0)
            lockExposure = p.getBoolean("aeLock", false)
            shutter = p.getInt("shutter", shutter)
            iso = p.getInt("iso", iso)
            manualFocus = p.getBoolean("manualFocus", false)
            focus = p.getInt("focus", focus)
            antiFlicker = p.getInt("antiFlicker", antiFlicker)
            opticalStabilization = p.getBoolean("ois", true)
        }
    }
}
