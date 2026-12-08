package br.pontecam

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.Range
import android.util.Size
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot

/** Codecs que sabemos enviar. AV1 entra aqui quando houver um aparelho que o codifique. */
enum class Codec(val mime: String, val id: String, val label: String) {
    HEVC(MediaFormat.MIMETYPE_VIDEO_HEVC, "hevc", "HEVC"),
    H264(MediaFormat.MIMETYPE_VIDEO_AVC, "h264", "H.264"),
}

/** Uma qualidade que a câmera principal e um codificador de hardware aceitam juntos. */
data class Profile(
    val codec: Codec,
    val width: Int,
    val height: Int,
    val fps: Int,
    val encoder: String,
    val maxBitrate: Int,
) {
    val id = "${codec.id}-${height}p$fps"
    override fun toString() = "${if (height == 2160) "4K" else "${height}p"}$fps ${codec.label}"
}

/** Lente utilizável sem perda: câmera a abrir e, se for o caso, o zoom a pedir. */
data class Lens(val cameraId: String, val zoom: Float, val label: String) {
    val id = "$cameraId@$zoom"
}

/** O que uma câmera declara saber fazer. */
class CameraCaps(val id: String, private val c: CameraCharacteristics) {
    val facing = c[CameraCharacteristics.LENS_FACING] ?: CameraMetadata.LENS_FACING_BACK
    val isBack = facing == CameraMetadata.LENS_FACING_BACK
    val focal = c[CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.firstOrNull() ?: 0f
    private val sensor = c[CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE]

    /** Distância focal equivalente em 35 mm, para comparar lentes. */
    val equivalent = sensor?.let { focal * 43.27f / hypot(it.width, it.height) } ?: 0f
    val activeWidth = c[CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE]?.width() ?: 0

    private val capabilities = c[CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES] ?: IntArray(0)
    val manualSensor = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in capabilities
    val isoRange: Range<Int>? = c[CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE]
    val exposureRange: Range<Long>? = c[CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE]
    val evRange: Range<Int> = c[CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE] ?: Range(0, 0)
    val evStep = c[CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP]?.toFloat() ?: 0f
    val minFocus = c[CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE] ?: 0f
    val afModes = c[CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES] ?: IntArray(0)
    val awbModes = c[CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES] ?: IntArray(0)
    val awbLock = c[CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE] == true
    val aeLock = c[CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE] == true
    val antiFlicker = c[CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES] ?: IntArray(0)
    val ois = c[CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION]
        ?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
    val videoStabilization = c[CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES]
        ?.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true
    val flash = c[CameraCharacteristics.FLASH_INFO_AVAILABLE] == true
    val zoomRange: Range<Float>? = c[CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE]
    val physicalIds: Set<String> = c.physicalCameraIds
    val level = c[CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL] ?: -1

    private val streams = c[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]
    private val fpsRanges = c[CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES] ?: emptyArray()
    val canManualFocus get() = minFocus > 0f

    /** Aceita gravar nesse tamanho a esse ritmo, com pixels próprios (sem ampliação). */
    fun supports(width: Int, height: Int, fps: Int): Boolean {
        val map = streams ?: return false
        val size = Size(width, height)
        if (map.getOutputSizes(MediaCodec::class.java)?.contains(size) != true) return false
        if (activeWidth < width) return false
        val duration = map.getOutputMinFrameDuration(MediaCodec::class.java, size)
        return duration <= 1_000_000_000L / fps + 100_000 && fpsRanges.any { it.upper == fps && it.lower <= fps }
    }
}

/** Pergunta ao aparelho o que ele faz; nada aqui é fixo para um modelo. */
object DeviceCaps {

    /** Em ordem de preferência: HEVC antes de H.264, 4K antes de 1080p. */
    private val FORMATS = listOf(
        Triple(3840, 2160, 30), Triple(1920, 1080, 30), Triple(1920, 1080, 60), Triple(1280, 720, 30),
    )

    private class Encoder(val name: String, val codec: Codec, val video: MediaCodecInfo.VideoCapabilities)

    fun cameras(context: Context): List<CameraCaps> {
        val manager = context.getSystemService(CameraManager::class.java)
        return manager.cameraIdList.mapNotNull { camera(manager, it) }
    }

    private fun camera(manager: CameraManager, id: String) =
        runCatching { CameraCaps(id, manager.getCameraCharacteristics(id)) }.getOrNull()

    fun mainCamera(cameras: List<CameraCaps>) = cameras.firstOrNull { it.isBack } ?: cameras.firstOrNull()

    private fun encoders(): List<Encoder> =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { it.isEncoder && it.isHardwareAccelerated && !it.isAlias }
            .flatMap { info ->
                Codec.entries.filter { codec -> info.supportedTypes.any { it.equals(codec.mime, true) } }
                    .mapNotNull { codec ->
                        info.getCapabilitiesForType(codec.mime).videoCapabilities
                            ?.let { Encoder(info.name, codec, it) }
                    }
            }

    private fun Encoder.accepts(width: Int, height: Int, fps: Int) =
        runCatching { video.areSizeAndRateSupported(width, height, fps.toDouble()) }.getOrDefault(false)

    fun profiles(context: Context): List<Profile> {
        val main = mainCamera(cameras(context)) ?: return emptyList()
        val encoders = encoders()
        return Codec.entries.flatMap { codec ->
            FORMATS.mapNotNull { (width, height, fps) ->
                if (!main.supports(width, height, fps)) return@mapNotNull null
                val encoder = encoders.firstOrNull { it.codec == codec && it.accepts(width, height, fps) }
                    ?: return@mapNotNull null
                Profile(codec, width, height, fps, encoder.name, encoder.video.bitrateRange.upper)
            }
        }
    }

    /**
     * Só o que não perde qualidade: outra lente cujo sensor tem pixels suficientes, ou o recorte
     * central do sensor principal enquanto sobram pixels para o vídeo.
     */
    fun lenses(context: Context, profile: Profile): List<Lens> {
        val manager = context.getSystemService(CameraManager::class.java)
        val cameras = cameras(context)
        val main = mainCamera(cameras) ?: return emptyList()
        val found = mutableListOf(Lens(main.id, 1f, "1x"))
        fun hasNear(ratio: Float) = found.any { abs(it.zoom - ratio) < ratio * 0.15f }
        fun inZoomRange(ratio: Float) = main.zoomRange?.let { ratio >= it.lower - 0.05f && ratio <= it.upper } == true

        // Câmera lógica (várias lentes atrás de um só identificador): troca pelo zoom, sem reiniciar.
        main.physicalIds.mapNotNull { camera(manager, it) }.forEach { lens ->
            if (main.equivalent <= 0f || lens.activeWidth < profile.width) return@forEach
            val ratio = lens.equivalent / main.equivalent
            if (!hasNear(ratio) && inZoomRange(ratio)) found.add(Lens(main.id, ratio, label(ratio)))
        }
        // Lentes traseiras expostas como câmeras separadas.
        cameras.filter { it.isBack && it.id != main.id && it.id !in main.physicalIds }.forEach { lens ->
            if (main.equivalent <= 0f || !lens.supports(profile.width, profile.height, profile.fps)) return@forEach
            val ratio = lens.equivalent / main.equivalent
            if (!hasNear(ratio)) found.add(Lens(lens.id, 1f, label(ratio)))
        }
        if (main.activeWidth >= profile.width * 2 && !hasNear(2f) && inZoomRange(2f)) {
            found.add(Lens(main.id, 2f, "2x"))
        }
        val front = cameras.firstOrNull {
            it.facing == CameraMetadata.LENS_FACING_FRONT && it.supports(profile.width, profile.height, profile.fps)
        }
        return found.sortedBy { order(it.label) } + listOfNotNull(front?.let { Lens(it.id, 1f, "Frontal") })
    }

    private fun order(label: String) = label.removeSuffix("x").replace(',', '.').toFloatOrNull() ?: 99f

    private fun label(ratio: Float): String {
        val text = String.format(Locale.US, "%.1f", ratio).removeSuffix(".0")
        return text.replace('.', ',') + "x"
    }

    /** Relatório em texto para conferir um aparelho novo. */
    fun report(context: Context): String = buildString {
        appendLine("${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        if (Build.VERSION.SDK_INT >= 31) appendLine("Chip: ${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}")
        appendLine("\nCÂMERAS")
        cameras(context).forEach { c ->
            appendLine(
                "#${c.id} ${if (c.isBack) "traseira" else "frontal"} · ${c.focal} mm " +
                    "(equiv. ${c.equivalent.toInt()} mm) · ${c.activeWidth} px de largura · nível ${c.level}",
            )
            appendLine("  vídeo: " + FORMATS.filter { (w, h, f) -> c.supports(w, h, f) }
                .joinToString { (_, h, f) -> "${h}p$f" })
            appendLine(
                "  manual=${c.manualSensor} iso=${c.isoRange} exposição_ns=${c.exposureRange} " +
                    "ev=${c.evRange}×${c.evStep} foco_min=${c.minFocus}",
            )
            appendLine(
                "  branco=${c.awbModes.toList()} cintilação=${c.antiFlicker.toList()} ois=${c.ois} " +
                    "estab_video=${c.videoStabilization} flash=${c.flash} zoom=${c.zoomRange} físicas=${c.physicalIds}",
            )
        }
        appendLine("\nCODIFICADORES DE HARDWARE")
        encoders().forEach { e ->
            appendLine(
                "${e.codec.label} ${e.name} · até ${e.video.supportedWidths.upper}×${e.video.supportedHeights.upper} " +
                    "· ${e.video.bitrateRange.upper / 1_000_000} Mbps",
            )
            appendLine("  " + listOf(Triple(3840, 2160, 60)).plus(FORMATS)
                .filter { (w, h, f) -> e.accepts(w, h, f) }.joinToString { (_, h, f) -> "${h}p$f" })
        }
        val profiles = profiles(context)
        appendLine("\nQUALIDADES OFERECIDAS")
        profiles.forEach { p -> appendLine("$p · lentes: ${lenses(context, p).joinToString { it.label }}") }
    }
}
