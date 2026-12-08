package br.pontecam

import android.graphics.Bitmap
import android.graphics.Color
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureResult
import android.os.Handler
import android.util.Log
import android.view.PixelCopy
import android.view.Surface
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.pow

/**
 * Obturador fixo com ISO automático, ou o contrário, para câmeras que não fazem isso sozinhas. Quem
 * faz é usada direto ([CameraCaps.nativeShutterPriority]); muitas (o G86 entre elas) só têm "tudo
 * automático" ou "tudo manual", e aí o app faz: primeiro deixa a câmera no automático por um
 * instante e guarda o brilho que ela escolheu; depois fixa um valor e ajusta o outro para manter esse
 * brilho, medido numa miniatura da prévia.
 */
class SemiAuto(
    private val preview: Surface,
    private val handler: Handler,
    private val caps: CameraCaps,
    private val fps: Int,
    private val image: ImageSettings,
    private val apply: () -> Unit,
) {
    /** Exposição (ns) e ISO a usar; null enquanto a câmera estiver no automático. */
    var values: Pair<Long, Int>? = null
        private set

    private val thumbnail = Bitmap.createBitmap(64, 36, Bitmap.Config.ARGB_8888)
    private var frames = 0
    private var target = 0f
    private var product = 0.0        // exposição × ISO: a quantidade de luz que se quer
    private var measuring = false
    private var mode = ImageSettings.EXPOSURE_AUTO

    private val active
        get() = caps.manualSensor && caps.exposureRange != null && caps.isoRange != null &&
            (image.exposureMode == ImageSettings.EXPOSURE_SHUTTER || image.exposureMode == ImageSettings.EXPOSURE_ISO) &&
            image.nativePriority(caps) == CameraMetadata.CONTROL_AE_PRIORITY_MODE_OFF

    /** Chamado quando os controles mudam, antes de aplicar. */
    fun settingsChanged() {
        if (image.exposureMode != mode) {
            mode = image.exposureMode
            values = null
            frames = 0
        } else if (values != null) {
            compute() // mudou o valor fixo: o outro compensa na hora
        }
    }

    fun onFrame(result: CaptureResult) {
        if (!active) {
            values = null
            return
        }
        mode = image.exposureMode
        frames++
        if (values == null) calibrate(result) else if (frames % (fps / 5) == 0) measure(::correct)
    }

    private fun calibrate(result: CaptureResult) {
        if (frames < fps) return
        val state = result.get(CaptureResult.CONTROL_AE_STATE)
        val settled = state == CameraMetadata.CONTROL_AE_STATE_CONVERGED ||
            state == CameraMetadata.CONTROL_AE_STATE_LOCKED
        if (!settled && frames < fps * 3) return
        val exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return
        val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: return
        measure { brightness ->
            if (values != null || !active) return@measure
            target = brightness
            product = exposure.toDouble() * iso
            compute()
            Log.i("PonteCam", "semiauto calibrado: brilho=$brightness valores=$values")
            apply()
        }
    }

    private fun correct(brightness: Float) {
        if (values == null || !active) return
        // A compensação (EV) desloca o brilho desejado; 2,2 aproxima a curva da imagem.
        val goal = (target * 2f.pow(image.evSixths / 6f / 2.2f)).coerceAtMost(0.95f)
        val error = 2.2f * log2(goal / brightness)
        if (abs(error) < 0.15f) return
        product *= 2.0.pow((error * 0.4f).coerceIn(-0.25f, 0.25f).toDouble())
        val before = values
        compute()
        if (values != before) apply()
    }

    private fun compute() {
        val exposureRange = caps.exposureRange ?: return
        val isoRange = caps.isoRange ?: return
        val longest = minOf(exposureRange.upper, 1_000_000_000L / fps)
        val exposure: Long
        val iso: Int
        if (image.exposureMode == ImageSettings.EXPOSURE_SHUTTER) {
            exposure = (1_000_000_000L / image.shutter).coerceIn(exposureRange.lower, longest)
            iso = isoRange.clamp((product / exposure).toInt())
        } else {
            iso = isoRange.clamp(image.iso)
            exposure = (product / iso).toLong().coerceIn(exposureRange.lower, longest)
        }
        values = exposure to iso
        // No limite, não acumula erro: senão demoraria a voltar quando a luz mudasse.
        product = exposure.toDouble() * iso
    }

    private fun measure(then: (Float) -> Unit) {
        if (measuring || !preview.isValid) return
        measuring = true
        runCatching {
            PixelCopy.request(preview, thumbnail, { status ->
                measuring = false
                if (status != PixelCopy.SUCCESS) return@request
                val pixels = IntArray(thumbnail.width * thumbnail.height)
                thumbnail.getPixels(pixels, 0, thumbnail.width, 0, 0, thumbnail.width, thumbnail.height)
                var sum = 0f
                for (p in pixels) {
                    sum += 0.2126f * Color.red(p) + 0.7152f * Color.green(p) + 0.0722f * Color.blue(p)
                }
                then((sum / pixels.size / 255f).coerceAtLeast(0.01f))
            }, handler)
        }.onFailure {
            measuring = false
            Log.e("PonteCam", "medição da prévia", it)
        }
    }
}
