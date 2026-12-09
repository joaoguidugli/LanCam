package br.lancam

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Range
import android.view.Surface
import com.pedro.common.ConnectChecker
import com.pedro.common.VideoCodec
import com.pedro.srt.srt.SrtClient
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.concurrent.Executor

/** Para onde enviar: o plugin do OBS (TCP próprio) ou SRT. */
data class Link(
    val host: String,
    val pluginMode: Boolean,
    val pluginPort: Int,
    val srtPort: Int,
    val latencyMs: Int,
    val code: String,
) {
    // Vai para o registro de problemas, que é compartilhado: sem o código de pareamento.
    override fun toString() =
        "Link(host=$host, plugin=$pluginMode, porta=${if (pluginMode) pluginPort else srtPort}, buffer=$latencyMs)"
}

/** O que só existe no modo plugin, em que o PC fala de volta: tally e controle remoto. */
class Remote(
    val onTally: (Int) -> Unit,
    /** Os controles atuais, em JSON (ver [toJson]). Chamado fora da thread da tela. */
    val controls: () -> String,
    val onCommand: (String) -> Unit,
)

/**
 * Câmera ligada enquanto a tela está aberta (prévia). Ao entrar no ar, o codificador passa a receber
 * os quadros, sem reabrir a câmera: foco, exposição e branco continuam como estavam.
 */
class Streamer(
    private val context: Context,
    private val preview: Surface,
    private val profile: Profile,
    bitrate: Int,
    private var lens: Lens,
    private val lenses: List<Lens>,
    private val image: ImageSettings,
    private val lowLatency: Boolean,
    private val onError: (String) -> Unit,
) {
    val bitrate = bitrate.coerceAtMost(profile.maxBitrate)
    private val caps = DeviceCaps.cameras(context).first { it.id == lens.cameraId }
    private var fast = lowLatency && caps.offersLowLatency(profile.fps)
    private val bitstream = Bitstream.of(profile.codec)

    private val thread = HandlerThread("lancam").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }
    private val timecodes = TimecodeClock(profile.fps)
    private val semiAuto = SemiAuto(preview, handler, caps, profile.fps, image, ::applyImage)
    // Relógio em que a câmera marca os quadros do codificador; descoberto no primeiro quadro.
    private var sensorClockIsBoottime: Boolean? = null

    private var codec: MediaCodec? = null
    private var encoderSurface: Surface? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var request: CaptureRequest.Builder? = null
    private var air: OnAir? = null

    private var results = 0
    private var settled = false
    private var focusRegion: MeteringRectangle? = null
    private var focusFrames = -1       // quadros desde o toque; -1 quando não há busca em andamento
    /** Chamado quando a câmera não consegue focar no ponto tocado. */
    var onFocusFailed: () -> Unit = {}

    @Volatile private var stopped = false
    private var sendAudio = false

    // O envio e a gravação dividem o relógio do PC, o microfone e os quadros.
    @Volatile private var recorder: Recorder? = null
    @Volatile private var microphone: Microphone? = null
    @Volatile private var clock: ClockSync? = null
    private var clockHost = ""
    private var frame = 0
    @Volatile private var delayMs = 0L

    /** Segundos já gravados e minutos que ainda cabem; nulo se não estiver gravando. */
    val recording: Pair<Long, Long>? get() = recorder?.let { it.seconds to it.minutesLeft }

    /** Liga ou desliga o envio do som do celular; vale na hora se já estiver no ar pelo plugin. */
    fun setAudio(on: Boolean) {
        handler.post {
            sendAudio = on
            updateAudio()
        }
    }

    /** Grava no celular, esteja no ar ou não. [host] é o PC que dá a hora; pode estar vazio. */
    fun startRecording(host: String, cameraNumber: Int, withAudio: Boolean, onFailure: (String) -> Unit) {
        handler.post {
            if (recorder != null || stopped) return@post
            recorder = Recorder(context, profile, bitrate, cameraNumber, withAudio) { message ->
                handler.post { endRecording() }
                onFailure(message)
            }
            if (air == null) clockHost = host
            updateClock()
            updateAudio()
            updateTarget()
            requestKeyFrame() // o arquivo começa num quadro-chave
        }
    }

    fun stopRecording() {
        handler.post { endRecording() }
    }

    private fun endRecording() {
        val current = recorder ?: return
        recorder = null
        current.stop()
        if (stopped) return
        updateAudio()
        updateClock()
        updateTarget()
    }

    private fun updateClock() {
        val needed = (recorder != null || air != null) && clockHost.isNotEmpty()
        if (needed && clock == null) clock = ClockSync(clockHost).also { it.start() }
        if (!needed) {
            clock?.stop()
            clock = null
        }
    }

    /** O microfone fica ligado enquanto a gravação ou o envio precisarem dele. */
    private fun updateAudio() {
        val granted = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val needed = granted && (recorder != null || sendAudio && air?.sendsAudio == true)
        if (needed && microphone == null) {
            microphone = Microphone(context) { pcm, channels, captureUs ->
                recorder?.audio(pcm, channels, captureUs)
                val capturePc = clock?.estimate?.let { captureUs + it.offsetUs } ?: 0L
                air?.audio(pcm, channels, capturePc)
            }.also { it.start() }
        } else if (!needed) {
            microphone?.stop()
            microphone = null
        }
    }

    /** A câmera só alimenta o codificador quando alguém vai usar os quadros. */
    private fun updateTarget() {
        val builder = request ?: return
        val surface = encoderSurface ?: return
        if (air?.transmit == true || recorder != null) builder.addTarget(surface) else builder.removeTarget(surface)
        applyImage()
    }

    /** Abre a câmera e mostra a prévia. */
    fun open() {
        handler.post {
            AppLog.i("abrindo câmera ${lens.cameraId} (${lens.label}), $profile a $bitrate bps, baixo atraso=$fast, $image")
            runCatching {
                startEncoder()
                openCamera()
            }.onFailure { fail("Falha ao abrir a câmera: ${it.message}", it) }
        }
    }

    /**
     * Liga ao PC. Com [transmit], envia a imagem; sem, fica em espera (só no modo plugin), mandando o
     * estado e recebendo comandos. [remote] não serve ao SRT, que não tem canal de volta.
     */
    fun connect(link: Link, remote: Remote, transmit: Boolean, onStatus: (String) -> Unit) {
        handler.post {
            AppLog.i("${if (transmit) "iniciar envio" else "em espera"}: $link")
            air?.close()
            air = OnAir(link, remote, transmit, onStatus)
            if (clockHost != link.host) {
                clock?.stop()
                clock = null
                clockHost = link.host
            }
            updateClock()
            // Se a câmera ainda está abrindo, o envio começa quando ela terminar.
            startSending()
        }
    }

    fun goOffline() {
        handler.post {
            val current = air ?: return@post
            air = null
            AppLog.i("parar envio")
            current.close()
            updateAudio()
            updateClock()
            updateTarget()
        }
    }

    fun close() {
        stopped = true
        handler.post {
            AppLog.i("fechando câmera")
            endRecording()
            air?.close()
            air = null
            microphone?.stop()
            microphone = null
            clock?.stop()
            clock = null
            runCatching { session?.close() }
            runCatching { camera?.close() }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { encoderSurface?.release() }
            thread.quitSafely()
        }
    }

    private fun startSending() {
        val current = air ?: return
        if (request == null) return
        updateTarget()
        current.start()
        updateAudio()
        if (current.transmit) requestKeyFrame()
    }

    private fun startEncoder() {
        val encoder = MediaCodec.createByCodecName(profile.encoder)
        val format = MediaFormat.createVideoFormat(profile.codec.mime, profile.width, profile.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            setInteger(MediaFormat.KEY_FRAME_RATE, profile.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            // Pedidos de baixa latência; o codificador ignora o que não suportar.
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_LATENCY, 1)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        }
        // Sem pedir, o H.264 sai em Baseline, que gasta bem mais bits pela mesma imagem.
        if (profile.codec == Codec.H264) {
            encoder.codecInfo.getCapabilitiesForType(profile.codec.mime).profileLevels
                .filter { it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh }
                .maxByOrNull { it.level }
                ?.let {
                    format.setInteger(MediaFormat.KEY_PROFILE, it.profile)
                    format.setInteger(MediaFormat.KEY_LEVEL, it.level)
                }
        }
        encoder.setCallback(callback, handler)
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoderSurface = encoder.createInputSurface()
        encoder.start()
        codec = encoder
    }

    @SuppressLint("MissingPermission") // a Activity só chama open() com a permissão concedida
    private fun openCamera() {
        val manager = context.getSystemService(CameraManager::class.java)
        manager.openCamera(lens.cameraId, executor, object : CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                if (stopped) return device.close()
                camera = device
                createSession(device)
            }

            override fun onDisconnected(device: CameraDevice) = device.close()

            override fun onError(device: CameraDevice, error: Int) {
                device.close()
                fail("Erro da câmera: $error")
            }
        })
    }

    private fun createSession(device: CameraDevice) {
        val surfaces = listOf(preview, encoderSurface!!)
        val configuration = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            surfaces.map { surface ->
                OutputConfiguration(surface).apply {
                    if (surface == encoderSurface && Build.VERSION.SDK_INT >= 33) {
                        timestampBase = OutputConfiguration.TIMESTAMP_BASE_MONOTONIC
                        if (fast) {
                            streamUseCase = CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_PREVIEW_VIDEO_STILL.toLong()
                        }
                    }
                }
            },
            executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (stopped) return
                    session = s
                    request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                        if (fast) askLowLatency(this)
                        addTarget(preview)
                        // A estabilização por software segura quadros; fica desligada pela latência.
                        set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                    }
                    if (air != null) startSending() else updateTarget()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (!fast) return fail("A câmera recusou $profile")
                    AppLog.w("a câmera recusou o baixo atraso em $profile; abrindo sem ele")
                    fast = false
                    createSession(device)
                }
            },
        )
        // O ajuste do fabricante precisa valer já na criação da sessão.
        if (fast) {
            configuration.setSessionParameters(device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(profile.fps, profile.fps))
                askLowLatency(this)
            }.build())
        }
        // O serviço de câmera pode falhar aqui (visto no G86 logo após reinstalar): avisa em vez de fechar.
        runCatching { device.createCaptureSession(configuration) }.onFailure {
            AppLog.w("sessão da câmera: $it")
            fail("A câmera não abriu: saia do app e volte")
        }
    }

    private fun askLowLatency(builder: CaptureRequest.Builder) {
        builder.set(CaptureRequest.Key(LOW_LATENCY_KEY, IntArray::class.java), intArrayOf(1))
    }

    /** Aplica os controles de imagem na câmera em funcionamento. */
    fun updateImage() {
        handler.post {
            AppLog.i("imagem: $image")
            semiAuto.settingsChanged()
            applyImage()
        }
    }

    /** Troca de lente na mesma câmera (zoom do aparelho), sem interromper o envio. */
    fun setZoom(next: Lens) {
        handler.post {
            lens = next
            releaseFocus()
        }
    }

    /**
     * Foca no ponto tocado e trava ali. [x] e [y] são frações da imagem já na posição do sensor.
     * Só o foco muda; a exposição não é tocada.
     */
    fun focusAt(x: Float, y: Float) {
        handler.post {
            val sensor = caps.activeArray
            // O vídeo 16:9 usa o centro do sensor: acha a área visível antes de converter o ponto.
            val width = minOf(sensor.width(), sensor.height() * 16 / 9)
            val height = width * 9 / 16
            val side = width / 10
            val left = ((sensor.width() - width) / 2 + x * width - side / 2).toInt()
                .coerceIn(0, sensor.width() - side)
            val top = ((sensor.height() - height) / 2 + y * height - side / 2).toInt()
                .coerceIn(0, sensor.height() - side)
            focusRegion = MeteringRectangle(left, top, side, side, MeteringRectangle.METERING_WEIGHT_MAX)
            applyImage()
            trigger(CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
            trigger(CaptureRequest.CONTROL_AF_TRIGGER_START)
            focusFrames = 0
        }
    }

    /** Área sem contraste: a lente iria parar em qualquer lugar. Melhor voltar ao automático. */
    private fun checkFocus(result: CaptureResult) {
        if (focusFrames < 0) return
        val state = result.get(CaptureResult.CONTROL_AF_STATE)
        focusFrames++
        // Os primeiros quadros ainda trazem o estado de antes do toque.
        if (focusFrames < 8) return
        val locked = state == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
        if (!locked && state != CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED) return
        AppLog.i("foco no toque: ${if (locked) "travado" else "falhou"} em $focusFrames quadros")
        focusFrames = -1
        if (!locked) {
            releaseFocus()
            onFocusFailed()
        }
    }

    /** Volta ao foco automático contínuo. */
    fun releaseFocus() {
        handler.post {
            focusFrames = -1
            if (focusRegion != null) {
                focusRegion = null
                trigger(CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
                request?.set(CaptureRequest.CONTROL_AF_REGIONS,
                    arrayOf(MeteringRectangle(caps.activeArray, MeteringRectangle.METERING_WEIGHT_DONT_CARE)))
            }
            applyImage()
        }
    }

    /** Pedido avulso ao autofoco; o pedido repetido continua sem gatilho. */
    private fun trigger(action: Int) {
        val builder = request ?: return
        runCatching {
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, action)
            session?.capture(builder.build(), null, handler)
        }.onFailure { AppLog.e("gatilho do foco", it) }
        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
    }

    private fun applyImage() {
        val builder = request ?: return
        if (stopped) return
        runCatching {
            if (caps.zoomRange != null) builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, lens.zoom)
            image.applyTo(builder, profile.fps, caps, semiAuto.values, settled)
            val region = focusRegion
            if (region != null && !image.manualFocus) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region))
            }
            session?.setRepeatingRequest(builder.build(), captureTiming, handler)
        }.onFailure { fail("A câmera recusou o ajuste: ${it.message}", it) }
    }

    /** Acompanha cada quadro da câmera: foco, exposição semiautomática e diagnóstico. */
    private val captureTiming = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult,
        ) {
            if (stopped) return
            checkFocus(result)
            semiAuto.onFrame(result)
            results++
            // Dois segundos de câmera aberta: já dá para travar branco e exposição, se pedidos.
            if (!settled && results >= profile.fps * 2) {
                settled = true
                if (image.lockWhiteBalance || image.lockExposure) applyImage()
            }
            if (results % profile.fps != 0) return
            val sensorNs = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            AppLog.i("camera_ms=${(SystemClock.elapsedRealtimeNanos() - sensorNs) / 1_000_000}" +
                " exposicao_us=${(result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0) / 1000}" +
                " iso=${result.get(CaptureResult.SENSOR_SENSITIVITY)}" +
                " pipeline=${result.get(CaptureResult.REQUEST_PIPELINE_DEPTH)}" +
                // Estado do foco: 4 = travado em foco, 5 = travado sem foco; distância em dioptrias.
                " af=${result.get(CaptureResult.CONTROL_AF_STATE)}" +
                " foco=${result.get(CaptureResult.LENS_FOCUS_DISTANCE)}" +
                // Em câmeras com várias lentes, confere se o aparelho trocou mesmo de lente.
                " lente=${result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)}",
                toFile = results % (profile.fps * 10) == 0)
        }
    }

    private val callback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            runCatching {
                bitstream.configure(format)
                air?.sendVideoInfo()
            }.onFailure { fail("Parâmetros do codificador não reconhecidos: ${it.message}", it) }
        }

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (stopped) return
            runCatching {
                val buffer = codec.getOutputBuffer(index) ?: return
                val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                if (!isConfig && info.size > 0) process(buffer, info)
                codec.releaseOutputBuffer(index, false)
            }.onFailure { AppLog.e("saída do codificador", it) }
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) =
            fail("Erro do codificador: ${e.message}", e)
    }

    private fun requestKeyFrame() {
        handler.post {
            runCatching {
                codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
            }
        }
    }

    /** O que o celular diz de si ao conectar no plugin. */
    private fun hello() = JSONObject()
        .put("modelo", "${Build.MANUFACTURER} ${Build.MODEL}")
        .put("codec", profile.codec.id)
        .put("largura", profile.width)
        .put("altura", profile.height)
        .put("fps", profile.fps)
        .put("bitrate", bitrate)
        .put("lentes", JSONArray(lenses.map { it.label }))
        .put("controles", JSONObject()
            .put("exposicao_manual", caps.manualSensor)
            .put("foco_manual", caps.canManualFocus)
            .put("lanterna", caps.flash)
            .put("estabilizacao", caps.ois))
        .toString()

    /** Carimba o quadro com timecode e hora, e o entrega ao envio e à gravação. */
    private fun process(encoded: ByteBuffer, info: MediaCodec.BufferInfo) {
        val current = air?.takeIf { it.transmit }
        val file = recorder
        if (current == null && file == null) return
        val sensorUs = info.presentationTimeUs
        // Cada aparelho marca os quadros no relógio monotônico (não conta o repouso) ou no de
        // inicialização (conta). O certo é o que dá uma idade pequena e positiva.
        val monotonicAge = System.nanoTime() / 1000 - sensorUs
        val boottimeAge = ClockSync.nowUs() - sensorUs
        val boottime = sensorClockIsBoottime
            ?: (monotonicAge !in 0..2_000_000 && boottimeAge in 0..2_000_000)
                .also { sensorClockIsBoottime = it }
        val ageUs = if (boottime) boottimeAge else monotonicAge
        // Média curta, para o número do painel não pular a cada quadro.
        delayMs = if (delayMs == 0L) ageUs / 1000 else (delayMs * 7 + ageUs / 1000) / 8
        val captureMono = ClockSync.nowUs() - ageUs
        val captureUtc = System.currentTimeMillis() * 1000 - ageUs
        val sync = clock?.estimate
        val capturePc = sync?.let { captureMono + it.offsetUs } ?: 0L
        // Com sincronia, o timecode segue o relógio do PC, o mesmo do áudio.
        val timecode = timecodes.next(sensorUs, if (sync != null) capturePc else captureUtc)
        val userData = TimeSei.userData(frame++, captureMono, captureUtc, capturePc, sync?.rttUs ?: 0L, ageUs)
        val nal = bitstream.sei(timecode, userData)

        encoded.position(info.offset)
        encoded.limit(info.offset + info.size)
        val picture = ByteArray(info.size).also { encoded.get(it) }
        val data = nal + bitstream.clean(picture)
        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0

        file?.video(data, captureMono, key, timecode, parameterSets())
        current?.send(data, key, sensorUs, info.flags)

        if (frame % profile.fps == 0) {
            val dropped = current?.dropped ?: 0
            AppLog.i("codificado_ms=${ageUs / 1000} descartados=$dropped relogio=${sync != null}",
                toFile = frame % (profile.fps * 10) == 0)
            current?.report(timecode, ageUs / 1000, sync != null)
        }
    }

    /** Parâmetros do fluxo como o MP4 os pede: um bloco no HEVC, SPS e PPS separados no H.264. */
    private fun parameterSets(): List<ByteArray> {
        if (profile.codec == Codec.HEVC) {
            return if (bitstream.parameterSets.isEmpty()) emptyList() else listOf(bitstream.parameterSets)
        }
        val sps = bitstream.sps ?: return emptyList()
        val pps = bitstream.pps ?: return emptyList()
        return listOf(Bitstream.START + sps, Bitstream.START + pps)
    }

    private fun fail(message: String, cause: Throwable? = null) {
        AppLog.e(message, cause)
        onError(message)
    }

    /** Um período no ar: conexão, relógio e contadores, descartados juntos ao parar. */
    private inner class OnAir(
        private val link: Link,
        private val remote: Remote,
        val transmit: Boolean,
        private val onStatus: (String) -> Unit,
    ) : ConnectChecker {
        private var lastState = ""
        @Volatile private var pairingProblem: String? = null
        private var client: SrtClient? = null
        private var direct: DirectSender? = null
        @Volatile private var connected = false
        @Volatile private var closed = false
        private var started = false
        private var firstPtsUs = -1L

        /** O som só vai pelo plugin. */
        val sendsAudio get() = transmit && direct != null && !closed

        val dropped: Long get() = direct?.dropped ?: client?.droppedVideoFrames ?: 0L

        fun audio(pcm: ByteArray, channels: Int, capturePcUs: Long) {
            if (sendAudio && transmit) direct?.sendAudio(pcm, channels, capturePcUs)
        }

        /** Aparelho, atraso no celular e controles, para o painel do OBS. */
        private fun state() = DeviceState.read(context).json()
            .put("transmitindo", transmit)
            .apply { if (transmit) put("atraso_ms", delayMs) }
            .put("qualidade", profile.toString())
            .apply { microphone?.let { put("audio_db", it.takePeakDb()) } }
            .apply { recording?.let { put("gravando_s", it.first).put("livre_min", it.second) } }
            .put("controles", JSONArray(remote.controls()))
            .toString()

        fun start() {
            if (started) return
            started = true
            if (link.pluginMode) {
                direct = DirectSender(
                    link.host, link.pluginPort, link.code, ::hello, ::requestKeyFrame,
                    ::state, remote.onTally, remote.onCommand,
                ) { ok, message, pairing ->
                    connected = ok
                    pairingProblem = message.takeIf { pairing }
                    val text = when {
                        transmit || pairing -> message
                        ok -> "Conectado ao OBS  ·  $profile  ·  em espera"
                        else -> "OBS não encontrado  ·  $profile  ·  pronto"
                    }
                    // Sem o OBS, a tentativa se repete a cada poucos segundos: registra só a mudança.
                    if (text != lastState) AppLog.i(if (ok || text == message) text else "$text ($message)")
                    lastState = text
                    report(text)
                }.also { it.start() }
            } else if (transmit) {
                client = SrtClient(this).also {
                    it.setVideoCodec(if (profile.codec == Codec.HEVC) VideoCodec.H265 else VideoCodec.H264)
                    it.setOnlyVideo(true)
                    it.setLatency(link.latencyMs)
                    it.setReTries(1000)
                    it.connect("srt://${link.host}:${link.srtPort}/lancam")
                }
            }
        }

        fun close() {
            closed = true
            client?.disconnect()
            direct?.stop()
        }

        fun sendVideoInfo() {
            val sps = bitstream.sps ?: return
            val pps = bitstream.pps ?: return
            client?.setVideoInfo(ByteBuffer.wrap(sps), ByteBuffer.wrap(pps), bitstream.vps?.let { ByteBuffer.wrap(it) })
        }

        fun send(data: ByteArray, key: Boolean, sensorUs: Long, flags: Int) {
            if (!started) return
            val plugin = direct
            if (plugin != null) {
                plugin.send(if (key) bitstream.parameterSets + data else data, key)
            } else {
                if (firstPtsUs < 0) firstPtsUs = sensorUs
                val out = MediaCodec.BufferInfo()
                out.set(0, data.size, sensorUs - firstPtsUs, flags)
                client?.sendVideo(ByteBuffer.wrap(data), out)
            }
        }

        /** Linha de estado na tela do celular, uma vez por segundo. */
        fun report(timecode: Timecode, ageMs: Long, synced: Boolean) = report(
            (if (connected) "Conectado" else pairingProblem ?: "Sem conexão") + "  ·  TC $timecode  ·  $ageMs ms" +
                (if (dropped > 0) "  ·  $dropped descartados" else "") +
                (if (!synced) "  ·  sem relógio do PC" else ""),
        )

        private fun report(message: String) {
            if (!closed) onStatus(message)
        }

        override fun onConnectionStarted(url: String) = report("Conectando a $url")

        override fun onConnectionSuccess() {
            AppLog.i("SRT conectado")
            // A biblioteca limpa os parâmetros a cada conexão; reenvia e pede um quadro-chave.
            handler.post { sendVideoInfo() }
            requestKeyFrame()
            connected = true
            report("Conectado")
        }

        override fun onConnectionFailed(reason: String) {
            connected = false
            AppLog.w("SRT sem conexão: $reason")
            report("Sem conexão ($reason). Tentando de novo…")
            if (!closed) client?.reConnect(1000)
        }

        override fun onDisconnect() = Unit
        override fun onAuthError() = report("Erro de autenticação")
        override fun onAuthSuccess() = Unit
        override fun onNewBitrate(bitrate: Long) = Unit
    }
}
