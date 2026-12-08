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

/** Câmera -> codificador HEVC de hardware -> SRT, com a hora de captura em cada quadro. */
class Streamer(
    private val context: Context,
    private val preview: Surface,
    private val host: String,
    port: Int,
    private val bitrate: Int,
    private val latencyMs: Int,
    private val pluginMode: Boolean,
    pluginPort: Int,
    private val image: ImageSettings,
    private val onStatus: (String) -> Unit,
) : ConnectChecker {

    private val url = "srt://$host:$port/pontecam"
    private val thread = HandlerThread("pontecam").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }
    private val client = SrtClient(this)
    private val clock = ClockSync(host)
    private val timecodes = TimecodeClock(FPS)

    private var codec: MediaCodec? = null
    private var encoderSurface: Surface? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    @Volatile private var connected = false
    // Modo "Plugin OBS": quadros direto por TCP (docs/protocolo-video.md).
    private var request: CaptureRequest.Builder? = null
    private val direct = DirectSender(host, pluginPort, ::requestKeyFrame) { ok, message ->
        connected = ok
        onStatus(message)
    }
    private var parameterSets = ByteArray(0)
    private var results = 0

    private var frame = 0
    private var firstPtsUs = -1L
    private var videoInfo: List<ByteBuffer>? = null
    @Volatile private var stopped = false

    fun start() {
        clock.start()
        client.setVideoCodec(VideoCodec.H265)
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
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, WIDTH, HEIGHT).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            // Pedidos de baixa latência; o codificador ignora o que não suportar.
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_LATENCY, 1)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC)
        encoder.setCallback(callback, handler)
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoderSurface = encoder.createInputSurface()
        encoder.start()
        codec = encoder    }

    @SuppressLint("MissingPermission") // a Activity só chama start() com a permissão concedida
    private fun openCamera() {
        val manager = context.getSystemService(CameraManager::class.java)
        manager.openCamera(CAMERA_ID, executor, object : CameraDevice.StateCallback() {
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

                override fun onConfigureFailed(s: CameraCaptureSession) = fail("A câmera recusou 4K30")
            },
        ))
    }

    /** Aplica os controles de imagem na câmera em funcionamento. */
    fun updateImage() {
        handler.post { applyImage() }
    }

    private fun applyImage() {
        val builder = request ?: return
        runCatching {
            image.applyTo(builder, FPS)
            session?.setRepeatingRequest(builder.build(), captureTiming, handler)
        }.onFailure { fail("A câmera recusou o ajuste: ${it.message}", it) }
    }

    /** Diagnóstico: quanto a câmera leva, da exposição até devolver o quadro. */
    private val captureTiming = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult,
        ) {
            if (++results % FPS != 0) return
            val sensorNs = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            Log.i(TAG, "camera_ms=${(SystemClock.elapsedRealtimeNanos() - sensorNs) / 1_000_000}" +
                " exposicao_ms=${(result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0) / 1_000_000}" +
                " pipeline=${result.get(CaptureResult.REQUEST_PIPELINE_DEPTH)}")
        }
    }

    private val callback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            val csd = format.getByteBuffer("csd-0") ?: return
            parameterSets = ByteArray(csd.remaining()).also { csd.duplicate().get(it) }
            videoInfo = splitNals(csd)
            sendVideoInfo()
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
        // A saída para o codificador usa o relógio monotônico, que não conta o tempo em repouso.
        val ageUs = System.nanoTime() / 1000 - sensorUs
        val captureMono = ClockSync.nowUs() - ageUs
        val captureUtc = System.currentTimeMillis() * 1000 - ageUs
        val sync = clock.estimate
        val capturePc = sync?.let { captureMono + it.offsetUs } ?: 0L
        // Com sincronia, o timecode segue o relógio do PC, o mesmo do áudio.
        val timecode = timecodes.next(sensorUs, if (sync != null) capturePc else captureUtc)
        val nal = TimeSei.build(timecode, frame++, captureMono, captureUtc, capturePc, sync?.rttUs ?: 0L, ageUs)

        val data = ByteArray(nal.size + info.size)
        nal.copyInto(data)
        encoded.position(info.offset)
        encoded.limit(info.offset + info.size)
        encoded.get(data, nal.size, info.size)

        if (firstPtsUs < 0) firstPtsUs = sensorUs
        val out = MediaCodec.BufferInfo()
        out.set(0, data.size, sensorUs - firstPtsUs, info.flags)
        if (pluginMode) {
            val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
            direct.send(if (key) parameterSets + data else data, key)
        } else {
            client.sendVideo(ByteBuffer.wrap(data), out)
        }
        if (frame % FPS == 0) Log.i(TAG, "codificado_ms=${ageUs / 1000}")

        if (frame % FPS == 0) {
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
        val nals = videoInfo ?: return
        fun ofType(type: Int) = nals.firstOrNull { (it.get(0).toInt() shr 1 and 0x3F) == type }
        val vps = ofType(32) ?: return
        val sps = ofType(33) ?: return
        val pps = ofType(34) ?: return
        client.setVideoInfo(sps.duplicate(), pps.duplicate(), vps.duplicate())
    }

    /** Separa um bloco Annex-B em unidades NAL, sem os códigos de início. */
    private fun splitNals(buffer: ByteBuffer): List<ByteBuffer> {
        val bytes = ByteArray(buffer.remaining()).also { buffer.duplicate().get(it) }
        val starts = (0..bytes.size - 3).filter {
            bytes[it] == 0.toByte() && bytes[it + 1] == 0.toByte() && bytes[it + 2] == 1.toByte()
        }
        return starts.mapIndexed { i, start ->
            var end = starts.getOrNull(i + 1) ?: bytes.size
            while (end > start + 3 && bytes[end - 1] == 0.toByte()) end--
            ByteBuffer.wrap(bytes.copyOfRange(start + 3, end))
        }
    }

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
        const val CAMERA_ID = "0"
        const val WIDTH = 3840
        const val HEIGHT = 2160
        const val FPS = 30
    }
}
