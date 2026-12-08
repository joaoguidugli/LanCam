package br.pontecam

import android.content.SharedPreferences
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CameraMetadata
import android.util.Range

/**
 * Controles de imagem. Não há zoom: o G86 não tem teleobjetiva, e zoom digital perde qualidade.
 * Faixas lidas da câmera traseira do aparelho (docs/g86-capacidades.md).
 */
data class ImageSettings(
    var whiteBalance: Int = CameraMetadata.CONTROL_AWB_MODE_AUTO,
    var lockWhiteBalance: Boolean = false,
    var manualExposure: Boolean = false,
    var evSixths: Int = 0,          // compensação em passos de 1/6 EV
    var lockExposure: Boolean = false,
    var shutter: Int = 60,          // 1/shutter segundo
    var iso: Int = 400,
    var manualFocus: Boolean = false,
    var focus: Int = 10,            // 0 = infinito, 100 = 10 cm
    var antiFlicker: Int = CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_60HZ,
    var opticalStabilization: Boolean = true,
    var torch: Boolean = false,
) {
    /** Define todas as chaves sempre, para que desligar uma opção volte ao automático. */
    fun applyTo(request: CaptureRequest.Builder, fps: Int) = with(request) {
        set(CaptureRequest.CONTROL_AWB_MODE, whiteBalance)
        set(CaptureRequest.CONTROL_AWB_LOCK, lockWhiteBalance)
        set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(fps, fps))
        set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, antiFlicker)
        if (manualExposure) {
            set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            set(CaptureRequest.SENSOR_EXPOSURE_TIME, 1_000_000_000L / shutter)
            set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            set(CaptureRequest.SENSOR_FRAME_DURATION, 1_000_000_000L / fps)
        } else {
            set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evSixths)
            set(CaptureRequest.CONTROL_AE_LOCK, lockExposure)
        }
        if (manualFocus) {
            set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            set(CaptureRequest.LENS_FOCUS_DISTANCE, focus / 10f)
        } else {
            set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        }
        set(
            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
            if (opticalStabilization) CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
            else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF,
        )
        set(
            CaptureRequest.FLASH_MODE,
            if (torch) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF,
        )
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
