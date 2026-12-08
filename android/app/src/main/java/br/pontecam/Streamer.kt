package br.pontecam

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.os.Build
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import com.pedro.common.ConnectChecker
import com.pedro.common.VideoCodec
import com.pedro.srt.srt.SrtClient
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject

/** Câmera -> codificador de hardware -> plugin ou SRT, com a hora de captura em cada quadro. */
class Streamer(
    private val context: Context,
    private val preview: Surface,
    private val host: String,
    port: Int,
    bitrate: Int,
    private val latencyMs: Int,
    private val pluginMode: Boolean,
    pluginPort: Int,
    private val profile: Profile,
    private var lens: Lens,
    private val lenses: List<Lens>,
    private val image: ImageSettings,
    private val onStatus: (String) -> Unit,
) : ConnectChecker {

    private val bitrate = bitrate.coerceAtMost(profile.maxBitrate)
    private val caps = DeviceCaps.cameras(context).first { it.id == lens.cameraId }
    private val bitstream = Bitstream.of(profile.codec)

    private val url = "srt://$host:$port/pontecam"
    private val thread = HandlerThread("pontecam").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }
    private val client = SrtClient(this)
    private val clock = ClockSync(host)
    private val timecodes = TimecodeClock(profile.fps)
    // Relógio em que a câmera marca os quadros do codificador; descoberto no primeiro quadro.
    private var sensorClockIsBoottime: Boolean? = null

    private var codec: MediaCodec? = null
    private var encoderSurface: Surface? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    @Volatile private var connected = false
    // Modo "Plugin OBS": quadros direto por TCP (docs/protocolo-video.md).
    private var request: CaptureRequest.Builder? = null
    private val direct = DirectSender(host, pluginPort, ::hello, ::requestKeyFrame) { ok, message ->
        connected = ok
        onStatus(message)
    }
    private var results = 0

    private var frame = 0
    private var firstPtsUs = -1L
    @Volatile private var stopped = false

    fun start() {
        clock.start()
        client.setVideoCodec(if (profile.codec == Codec.HEVC) VideoCodec.H265 else VideoCodec.H264)
        client.setOnlyVideo(true)
        client.setLatency(latencyMs)
        client.setReTries(1000)
        handler.post {
            runCatching {
                startEncoder()
                openCamera()
            }.onFailure { fail("Falha ao iniciar: ${it.message}", it) }
        }
    }

    fun stop() {
        stopped = true
        handler.post {
            runCatching { session?.close() }
            runCatching { camera?.close() }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { encoderSurface?.release() }
            client.disconnect()
            direct.stop()
            clock.stop()
            thread.quitSafely()
        }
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

    @SuppressLint("MissingPermission") // a Activity só chama start() com a permissão concedida
    private fun openCamera() {
        val manager = context.getSystemService(CameraManager::class.java)
        manager.openCamera(lens.cameraId, executor,object : CameraDevice.StateCallback() {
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
        device.createCaptureSession(SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            surfaces.map { surface ->
                OutputConfiguration(surface).apply {
                    if (surface == encoderSurface && Build.VERSION.SDK_INT >= 33) {
                        timestampBase = OutputConfiguration.TIMESTAMP_BASE_MONOTONIC
                    }
                }
            },
            executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (stopped) return
                    session = s
                    request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                        surfaces.forEach { addTarget(it) }
                        // A estabilização por software segura quadros; fica desligada pela latência.
                        set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                    }
                    applyImage()
                    if (pluginMode) direct.start() else client.connect(url)
                }

                override fun onConfigureFailed(s: CameraCaptureSession) = fail("A câmera recusou $profile")
            },
        ))
    }

    /** Aplica os controles de imagem na câmera em funcionamento. */
    fun updateImage() {
        handler.post { applyImage() }
    }

    /** Troca de lente na mesma câmera (zoom do aparelho), sem interromper o envio. */
    fun setZoom(next: Lens) {
        handler.post {
            lens = next
            applyImage()
        }
    }

    private fun applyImage() {
        val builder = request ?: return
        runCatching {
            if (caps.zoomRange != null) builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, lens.zoom)
            image.applyTo(builder, profile.fps, caps)
            session?.setRepeatingRequest(builder.build(), captureTiming, handler)
        }.onFailure { fail("A câmera recusou o ajuste: ${it.message}", it) }
    }

    /** Diagnóstico: quanto a câmera leva, da exposição até devolver o quadro. */
    private val captureTiming = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult,
        ) {
            if (++results % profile.fps != 0) return
            val sensorNs = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            Log.i(TAG, "camera_ms=${(SystemClock.elapsedRealtimeNanos() - sensorNs) / 1_000_000}" +
                " exposicao_ms=${(result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0) / 1_000_000}" +
                " pipeline=${result.get(CaptureResult.REQUEST_PIPELINE_DEPTH)}" +
                // Em câmeras com várias lentes, confere se o aparelho trocou mesmo de lente.
                " lente=${result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)}")
        }
    }

    private val callback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            runCatching {
                bitstream.configure(format)
                sendVideoInfo()
            }.onFailure { fail("Parâmetros do codificador não reconhecidos: ${it.message}", it) }
        }

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (stopped) return
            runCatching {
                val buffer = codec.getOutputBuffer(index) ?: return
                val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                if (!isConfig && info.size > 0) send(buffer, info)
                codec.releaseOutputBuffer(index, false)
            }.onFailure { Log.e(TAG, "saída do codificador", it) }
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) =
            fail("Erro do codificador: ${e.message}", e)
    }

    private fun send(encoded: ByteBuffer, info: MediaCodec.BufferInfo) {
        val sensorUs = info.presentationTimeUs
        // Cada aparelho marca os quadros no relógio monotônico (não conta o repouso) ou no de
        // inicialização (conta). O certo é o que dá uma idade pequena e positiva.
        val monotonicAge = System.nanoTime() / 1000 - sensorUs
        val boottimeAge = ClockSync.nowUs() - sensorUs
        val boottime = sensorClockIsBoottime
            ?: (monotonicAge !in 0..2_000_000 && boottimeAge in 0..2_000_000)
                .also { sensorClockIsBoottime = it }
        val ageUs = if (boottime) boottimeAge else monotonicAge
        val captureMono = ClockSync.nowUs() - ageUs
        val captureUtc = System.currentTimeMillis() * 1000 - ageUs
        val sync = clock.estimate
        val capturePc = sync?.let { captureMono + it.offsetUs } ?: 0L
        // Com sincronia, o timecode segue o relógio do PC, o mesmo do áudio.
        val timecode = timecodes.next(sensorUs, if (sync != null) capturePc else captureUtc)
        val userData = TimeSei.userData(frame++, captureMono, captureUtc, capturePc, sync?.rttUs ?: 0L, ageUs)
        val nal = bitstream.sei(timecode, userData)

        encoded.position(info.offset)
        encoded.limit(info.offset + info.size)
        val picture = ByteArray(info.size).also { encoded.get(it) }
        val data = nal + bitstream.clean(picture)

        if (firstPtsUs < 0) firstPtsUs = sensorUs
        val out = MediaCodec.BufferInfo()
        out.set(0, data.size, sensorUs - firstPtsUs, info.flags)
        if (pluginMode) {
            val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
            direct.send(if (key) bitstream.parameterSets + data else data, key)
        } else {
            client.sendVideo(ByteBuffer.wrap(data), out)
        }

        if (frame % profile.fps == 0) {
            Log.i(TAG, "codificado_ms=${ageUs / 1000}")
            val syncText = sync?.let { "relógio sincronizado (rtt ${it.rttUs / 1000} ms)" } ?: "sem sincronia de relógio"
            onStatus(
                (if (connected) "Conectado · " else "SEM CONEXÃO · ") + "TC $timecode ·câmera→codificado ${ageUs / 1000} ms · enviados ${if (pluginMode) direct.sent else client.sentVideoFrames} · " +
                    "descartados ${if (pluginMode) direct.dropped else client.droppedVideoFrames} · $syncText"
            )
        }
    }

    private fun requestKeyFrame() {
        handler.post {
            runCatching {
                codec?.setParameters(android.os.Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                })
            }
        }
    }

    private fun sendVideoInfo() {
        val sps = bitstream.sps ?: return
        val pps = bitstream.pps ?: return
        client.setVideoInfo(ByteBuffer.wrap(sps), ByteBuffer.wrap(pps), bitstream.vps?.let { ByteBuffer.wrap(it) })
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

    private fun fail(message: String, cause: Throwable? = null) {
        Log.e(TAG, message, cause)
        onStatus(message)
    }

    override fun onConnectionStarted(url: String) = onStatus("Conectando a $url")

    override fun onConnectionSuccess() {
        // A biblioteca limpa os parâmetros a cada conexão; reenvia e pede um quadro-chave.
        handler.post { sendVideoInfo() }
        requestKeyFrame()
        connected = true
        onStatus("Conectado")
    }

    override fun onConnectionFailed(reason: String) {
        connected = false
        onStatus("Sem conexão ($reason). Tentando de novo…")
        if (!stopped) client.reConnect(1000)
    }

    override fun onDisconnect() = onStatus("Parado")
    override fun onAuthError() = onStatus("Erro de autenticação")
    override fun onAuthSuccess() = Unit
    override fun onNewBitrate(bitrate: Long) = Unit

    private companion object {
        const val TAG = "PonteCam"
    }
}
