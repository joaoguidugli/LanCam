package br.pontecam

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.os.SystemClock
import android.provider.MediaStore
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.FragmentedMp4Muxer
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Grava no celular o mesmo vídeo já codificado, com o som em AAC, em MP4 fragmentado: se o app cair,
 * o arquivo abre até o último pedaço gravado. Tudo acontece numa thread própria, para o disco nunca
 * segurar a câmera. Os tempos de entrada são do relógio de inicialização (captura).
 */
class Recorder(
    private val context: Context,
    private val profile: Profile,
    private val videoBitrate: Int,
    private val cameraNumber: Int,
    private val withAudio: Boolean,
    private val onFailure: (String) -> Unit,
) {
    private class Sample(val track: Boolean, val data: ByteArray, val ptsUs: Long, val flags: Int)

    private val thread = HandlerThread("gravacao").apply { start() }
    private val handler = Handler(thread.looper)

    private var uri: Uri? = null
    private var file: ParcelFileDescriptor? = null
    private var muxer: FragmentedMp4Muxer? = null
    private var videoTrack = -1
    private var audioTrack = -1
    private var writing = false               // todas as faixas declaradas
    private val waiting = ArrayList<Sample>() // video = true
    private var startUs = -1L                 // captura do primeiro quadro-chave

    private var encoder: MediaCodec? = null
    private var earlyAudio = ArrayDeque<Triple<ByteArray, Int, Long>>()
    private var lastAudioUs = -1L
    private var primingLeft = PRIMING_BLOCKS
    private var channels = 0
    private var nextSpaceCheck = 0L
    private var done = false

    @Volatile var seconds = 0L
        private set
    @Volatile var minutesLeft = minutesFor(freeBytes())
        private set

    /** Um quadro codificado, em Annex-B, já com o SEI do timecode. */
    fun video(data: ByteArray, captureUs: Long, isKey: Boolean, timecode: Timecode, parameters: List<ByteArray>) {
        run {
            if (startUs < 0) {
                if (!isKey || parameters.isEmpty()) return@run
                open(captureUs, timecode, parameters)
            }
            add(Sample(true, data, captureUs - startUs, if (isKey) C.BUFFER_FLAG_KEY_FRAME else 0))
            seconds = (captureUs - startUs) / 1_000_000
            // Sem som em um segundo e meio: grava só a imagem.
            if (!writing && captureUs - startUs > 1_500_000) beginWriting()
            checkSpace()
        }
    }

    /** Um bloco de 10 ms do microfone. */
    fun audio(pcm: ByteArray, channelCount: Int, captureUs: Long) {
        if (!withAudio) return
        run {
            if (startUs < 0) {
                // O som chega antes do quadro do mesmo instante: guarda meio segundo.
                earlyAudio.addLast(Triple(pcm, channelCount, captureUs))
                while (earlyAudio.size > 50) earlyAudio.removeFirst()
            } else {
                encode(pcm, channelCount, captureUs)
            }
        }
    }

    fun stop() {
        handler.post { finish() }
        thread.quitSafely()
    }

    private fun run(action: () -> Unit) {
        handler.post {
            if (done) return@post
            runCatching(action).onFailure {
                AppLog.e("gravação", it)
                finish()
                onFailure("Gravação interrompida: ${it.message}")
            }
        }
    }

    private fun open(captureUs: Long, timecode: Timecode, parameters: List<ByteArray>) {
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        // O timecode do primeiro quadro vai no nome: editores não leem o de dentro do vídeo.
        val name = "PonteCam_cam${cameraNumber}_${date}_TC${timecode.toString().replace(':', '-')}.mp4"
        val resolver = context.contentResolver
        // Sem IS_PENDING: se o app cair, o arquivo continua visível.
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/PonteCam")
        }
        val created = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("não consegui criar o arquivo")
        uri = created
        val descriptor = resolver.openFileDescriptor(created, "w") ?: error("não consegui abrir o arquivo")
        file = descriptor
        val mp4 = FragmentedMp4Muxer.Builder(FileOutputStream(descriptor.fileDescriptor).channel).build()
        muxer = mp4
        videoTrack = mp4.addTrack(Format.Builder()
            .setSampleMimeType(profile.codec.mime)
            .setWidth(profile.width)
            .setHeight(profile.height)
            .setInitializationData(parameters)
            .setColorInfo(ColorInfo.Builder()
                .setColorSpace(C.COLOR_SPACE_BT709)
                .setColorRange(C.COLOR_RANGE_LIMITED)
                .setColorTransfer(C.COLOR_TRANSFER_SDR)
                .build())
            .build())
        startUs = captureUs
        AppLog.i("gravando em $name${if (withAudio) "" else " (sem áudio)"}")
        if (!withAudio) beginWriting()
        earlyAudio.forEach { encode(it.first, it.second, it.third) }
        earlyAudio.clear()
    }

    private fun add(sample: Sample) {
        if (writing) write(sample) else waiting.add(sample)
    }

    private fun write(sample: Sample) {
        val track = if (sample.track) videoTrack else audioTrack
        if (track < 0) return
        muxer?.writeSampleData(track, ByteBuffer.wrap(sample.data),
            BufferInfo(sample.ptsUs, sample.data.size, sample.flags))
    }

    private fun beginWriting() {
        writing = true
        waiting.forEach(::write)
        waiting.clear()
    }

    private fun encode(pcm: ByteArray, channelCount: Int, captureUs: Long) {
        // O som do arquivo começa exatamente no primeiro quadro: corta o que veio antes dele.
        val frameBytes = 2 * channelCount
        val skip = (maxOf(0, startUs - captureUs) * Microphone.RATE / 1_000_000).toInt() * frameBytes
        if (skip >= pcm.size) return
        val aac = encoder ?: MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).also {
            channels = channelCount
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, Microphone.RATE, channelCount)
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            format.setInteger(MediaFormat.KEY_BIT_RATE, if (channelCount == 2) AUDIO_BITRATE else AUDIO_BITRATE / 2)
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
            it.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            it.start()
            encoder = it
        }
        if (channelCount != channels) return
        val index = aac.dequeueInputBuffer(20_000)
        if (index >= 0) {
            aac.getInputBuffer(index)!!.apply { clear() }.put(pcm, skip, pcm.size - skip)
            aac.queueInputBuffer(index, 0, pcm.size - skip, maxOf(0, captureUs - startUs), 0)
        }
        drain(aac, 0)
    }

    private fun drain(aac: MediaCodec, waitUs: Long) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val index = aac.dequeueOutputBuffer(info, waitUs)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (!writing) {
                    audioTrack = muxer!!.addTrack(MediaFormatUtil.createFormatFromMediaFormat(aac.outputFormat))
                    beginWriting()
                }
                continue
            }
            if (index < 0) return
            var keep = info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
            // Os primeiros blocos são o aquecimento do codificador: mantê-los atrasaria o som.
            if (keep && primingLeft > 0) {
                primingLeft--
                keep = false
            }
            if (keep) {
                val buffer = aac.getOutputBuffer(index)!!
                buffer.position(info.offset)
                val data = ByteArray(info.size).also { buffer.get(it) }
                val captured = info.presentationTimeUs - PRIMING_BLOCKS * BLOCK_US
                add(Sample(false, data, audioTime(captured), C.BUFFER_FLAG_KEY_FRAME))
            }
            aac.releaseOutputBuffer(index, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
        }
    }

    /**
     * O codificador devolve tempos que oscilam uns 10 ms. No arquivo cada bloco AAC dura exatamente
     * 1024 amostras, puxado devagar para o relógio de captura, para não se afastar da imagem em
     * gravações longas. Um buraco de verdade (mais de 40 ms) é respeitado.
     */
    private fun audioTime(measured: Long): Long {
        val expected = lastAudioUs + BLOCK_US
        val error = measured - expected
        lastAudioUs = when {
            lastAudioUs < 0 -> maxOf(0, measured)
            error > 40_000 -> measured
            else -> expected + error / 64
        }
        return lastAudioUs
    }

    private fun checkSpace() {
        val now = SystemClock.elapsedRealtime()
        if (now < nextSpaceCheck) return
        nextSpaceCheck = now + 2000
        val free = freeBytes()
        minutesLeft = minutesFor(free)
        if (free < RESERVE_BYTES) error("o celular está sem espaço")
    }

    private fun freeBytes() = StatFs(Environment.getExternalStorageDirectory().path).availableBytes

    private fun minutesFor(free: Long) =
        maxOf(0, free - RESERVE_BYTES) * 8 / (videoBitrate + AUDIO_BITRATE) / 60

    private fun finish() {
        if (done) return
        done = true
        runCatching {
            encoder?.let { aac ->
                val index = aac.dequeueInputBuffer(20_000)
                if (index >= 0) aac.queueInputBuffer(index, 0, 0, lastAudioUs + 1, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                drain(aac, 20_000)
            }
        }.onFailure { AppLog.e("fim do áudio da gravação", it) }
        runCatching { encoder?.release() }
        runCatching {
            if (!writing && muxer != null) beginWriting()
            muxer?.close()
        }.onFailure { AppLog.e("fim da gravação", it) }
        runCatching { file?.close() }
        AppLog.i("gravação encerrada com ${seconds}s")
    }

    private companion object {
        const val AUDIO_BITRATE = 320_000
        const val BLOCK_US = 1024 * 1_000_000L / Microphone.RATE
        const val PRIMING_BLOCKS = 2 // 2048 amostras de atraso do AAC-LC, cerca de 43 ms
        const val RESERVE_BYTES = 500L * 1024 * 1024 // o celular não pode ficar sem espaço nenhum
    }
}
