package br.pontecam

import android.content.Context
import android.graphics.Rect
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
    val resolution = resolutionName(height, fps)
    override fun toString() = "$resolution ${codec.label}"
}

fun resolutionName(height: Int, fps: Int) = "${if (height == 2160) "4K" else "${height}p"}$fps"

/** Lente utilizável sem perda: câmera a abrir e, se for o caso, o zoom a pedir. */
data class Lens(val cameraId: String, val zoom: Float, val label: String) {
    val id = "$cameraId@$zoom"
}

/** O que uma câmera declara saber fazer. */
const val LOW_LATENCY_KEY = "com.mediatek.streamingfeature.hfpsMode"

class CameraCaps(val id: String, private val c: CameraCharacteristics) {
    val facing = c[CameraCharacteristics.LENS_FACING] ?: CameraMetadata.LENS_FACING_BACK
    val isBack = facing == CameraMetadata.LENS_FACING_BACK
    val focal = c[CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.firstOrNull() ?: 0f
    private val sensor = c[CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE]

    /** Distância focal equivalente em 35 mm, para comparar lentes. */
    val equivalent = sensor?.let { focal * 43.27f / hypot(it.width, it.height) } ?: 0f
    val activeArray: Rect = c[CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE] ?: Rect()
    val activeWidth = activeArray.width()
    val sensorOrientation = c[CameraCharacteristics.SENSOR_ORIENTATION] ?: 90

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
    /**
     * Modo de baixo atraso dos chips MediaTek: ajuste do fabricante mais um caso de uso do Android.
     * Encurta o caminho da câmera, mas muda o processamento da imagem; por isso é opcional.
     */
    private val hasLowLatency = Build.VERSION.SDK_INT >= 33 &&
        c.availableSessionKeys?.any { it.name == LOW_LATENCY_KEY } == true &&
        c[CameraCharacteristics.SCALER_AVAILABLE_STREAM_USE_CASES]
            ?.contains(CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_PREVIEW_VIDEO_STILL.toLong()) == true

    /** Só onde mediu ganho no G86: na traseira a 30 fps. A 60 não muda e na frontal piora. */
    fun offersLowLatency(fps: Int) = hasLowLatency && isBack && fps == 30
    val zoomRange: Range<Float>? = c[CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE]
    val physicalIds: Set<String> = c.physicalCameraIds
    val level = c[CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL] ?: -1

    private val streams = c[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]
    private val fpsRanges = c[CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES] ?: emptyArray()
    val canManualFocus get() = minFocus > 0f

    /** Modos "um valor fixo, o outro automático" feitos pela própria câmera (Android 16 em diante). */
    private val priorityModes: IntArray =
        if (Build.VERSION.SDK_INT >= 36) c[CameraCharacteristics.CONTROL_AE_AVAILABLE_PRIORITY_MODES] ?: IntArray(0)
        else IntArray(0)
    val nativeShutterPriority =
        CameraMetadata.CONTROL_AE_PRIORITY_MODE_SENSOR_EXPOSURE_TIME_PRIORITY in priorityModes
    val nativeIsoPriority =
        CameraMetadata.CONTROL_AE_PRIORITY_MODE_SENSOR_SENSITIVITY_PRIORITY in priorityModes
    val hasPriorityModes = nativeShutterPriority || nativeIsoPriority
    val canTapFocus = (c[CameraCharacteristics.CONTROL_MAX_REGIONS_AF] ?: 0) > 0 &&
        CameraMetadata.CONTROL_AF_MODE_AUTO in afModes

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

    fun hasHardwareAv1() = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
        info.isEncoder && info.isHardwareAccelerated &&
            info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AV1, true) }
    }

    /** Bitrate em Mbps que dá folga de qualidade em cada formato; o H.264 precisa de mais. */
    fun recommendedMbps(profile: Profile): Int {
        val hevc = when {
            profile.height >= 2160 -> 50
            profile.height >= 1080 && profile.fps >= 60 -> 30
            profile.height >= 1080 -> 20
            else -> 12
        }
        val mbps = if (profile.codec == Codec.HEVC) hevc else hevc * 8 / 5
        return minOf(mbps, profile.maxBitrate / 1_000_000)
    }

    /** O diagnóstico em linguagem de gente: a recomendação primeiro. Títulos em maiúsculas. */
    fun summary(context: Context): String = buildString {
        val cameras = cameras(context)
        val encoders = encoders()
        val profiles = profiles(context)
        val best = profiles.firstOrNull()

        appendLine("${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}")
        appendLine("\nRECOMENDADO")
        if (best == null) {
            appendLine("Nenhuma combinação de câmera e codificador de hardware serve. Compartilhe este relatório.")
        } else {
            appendLine("$best a ${recommendedMbps(best)} Mbps")
            appendLine("• É a maior resolução que a câmera e o codificador aceitam juntos.")
            appendLine(
                if (best.codec == Codec.HEVC) "• HEVC guarda mais detalhe que H.264 no mesmo bitrate."
                else "• Este aparelho não tem HEVC por hardware nessa resolução; H.264 pede mais bitrate.",
            )
            profiles.firstOrNull { it.height == 1080 && it.fps == 60 }?.let {
                appendLine("• Se o atraso pesar mais que a nitidez: $it (um quarto dos pixels do 4K).")
            }
            val main = mainCamera(cameras)
            if (main != null && profiles.none { it.height == 2160 && it.fps == 60 }) {
                val reason = if (!main.supports(3840, 2160, 60)) "a câmera não libera para apps"
                else "o codificador não acompanha"
                appendLine("• 4K60 fica de fora: $reason.")
            }
        }

        appendLine("\nCÂMERAS")
        cameras.forEach { c ->
            val name = when {
                c.id == mainCamera(cameras)?.id -> "Traseira principal"
                c.isBack -> "Traseira"
                else -> "Frontal"
            }
            appendLine("$name (equivale a ${c.equivalent.toInt()} mm)")
            val video = FORMATS.filter { (w, h, f) -> c.supports(w, h, f) }
            appendLine("• Vídeo: " + video.joinToString { (_, h, f) -> resolutionName(h, f) }.ifEmpty { "nenhum" })
            val iso = c.isoRange
            val exposure = c.exposureRange
            appendLine(
                if (c.manualSensor && iso != null && exposure != null) {
                    "• Exposição manual: ISO ${iso.lower} a ${iso.upper}, obturador 1/${1_000_000_000L / exposure.lower} " +
                        "a ${"%.1f".format(exposure.upper / 1e9)} s"
                } else "• Exposição só automática",
            )
            if (c.manualSensor) {
                fun who(native: Boolean) = if (native) "pela câmera" else "pelo app"
                appendLine(
                    "• Obturador fixo: ISO automático ${who(c.nativeShutterPriority)}; " +
                        "ISO fixo: obturador automático ${who(c.nativeIsoPriority)}",
                )
            }
            appendLine(
                if (c.canManualFocus) "• Foco manual (até ${(100 / c.minFocus).toInt()} cm)"
                else "• Foco fixo",
            )
            val extras = listOfNotNull(
                "estabilização óptica".takeIf { c.ois },
                "lanterna".takeIf { c.flash },
                "toque para focar".takeIf { c.canTapFocus },
            )
            if (extras.isNotEmpty()) appendLine("• Tem ${extras.joinToString()}")
        }

        appendLine("\nCODIFICADORES DE HARDWARE")
        Codec.entries.forEach { codec ->
            val found = encoders.filter { it.codec == codec }
            val top = FORMATS.firstOrNull { (w, h, f) -> found.any { it.accepts(w, h, f) } }
            if (top == null) appendLine("${codec.label}: não há")
            else appendLine(
                "${codec.label}: até ${resolutionName(top.second, top.third)}, " +
                    "máximo ${found.maxOf { it.video.bitrateRange.upper } / 1_000_000} Mbps",
            )
        }
        appendLine(
            if (hasHardwareAv1()) "AV1: o aparelho codifica, mas o app ainda não envia AV1"
            else "AV1: não há",
        )

        appendLine("\nLENTES SEM PERDA")
        profiles.distinctBy { it.resolution }.forEach { p ->
            appendLine("${p.resolution}: ${lenses(context, p).joinToString { it.label }}")
        }
    }

    /** Relatório técnico, anexado ao compartilhar, para entender um aparelho que não temos aqui. */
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
                    "estab_video=${c.videoStabilization} flash=${c.flash} zoom=${c.zoomRange} físicas=${c.physicalIds} " +
                    "prioridade_obturador=${c.nativeShutterPriority} prioridade_iso=${c.nativeIsoPriority}",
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
