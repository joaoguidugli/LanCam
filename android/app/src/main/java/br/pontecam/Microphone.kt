package br.pontecam

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaRecorder
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.log10

/**
 * Microfone a 48 kHz, 16 bits, sem tratamento automático quando o aparelho permite. Entrega blocos de
 * 10 ms com a hora de captura no relógio de inicialização, o mesmo usado para o vídeo.
 */
class Microphone(
    private val context: Context,
    private val onChunk: (pcm: ByteArray, channels: Int, captureMonoUs: Long) -> Unit,
) {
    @Volatile private var running = true

    /** Maior amostra desde a última leitura, para o medidor do painel. */
    @Volatile private var peak = 0

    fun start() {
        thread(name = "microfone", priority = Thread.MAX_PRIORITY) {
            runCatching { capture() }.onFailure { AppLog.e("microfone", it) }
        }
    }

    fun stop() {
        running = false
    }

    /** Nível de pico em dB (0 = máximo), e zera a contagem. */
    fun takePeakDb(): Int {
        val value = peak
        peak = 0
        return if (value == 0) SILENCE_DB else (20 * log10(value / 32768.0)).toInt().coerceAtLeast(SILENCE_DB)
    }

    @SuppressLint("MissingPermission") // a Activity só liga o áudio com a permissão concedida
    private fun open(source: Int, channels: Int): AudioRecord? {
        val mask = if (channels == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
        val minimum = AudioRecord.getMinBufferSize(RATE, mask, AudioFormat.ENCODING_PCM_16BIT)
        if (minimum <= 0) return null
        val record = runCatching {
            AudioRecord.Builder()
                .setAudioSource(source)
                .setAudioFormat(AudioFormat.Builder()
                    .setSampleRate(RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(mask)
                    .build())
                // Folga de 200 ms: atraso do sistema não pode perder amostras.
                .setBufferSizeInBytes(maxOf(minimum * 2, RATE / 5 * 2 * channels))
                .build()
        }.getOrNull() ?: return null
        if (record.state == AudioRecord.STATE_INITIALIZED) return record
        record.release()
        return null
    }

    private fun capture() {
        val manager = context.getSystemService(AudioManager::class.java)
        val raw = manager.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
        // "Reconhecimento de voz" é a alternativa sem ganho automático nem redução de ruído.
        val source = if (raw) MediaRecorder.AudioSource.UNPROCESSED
        else MediaRecorder.AudioSource.VOICE_RECOGNITION
        val record = open(source, 2) ?: open(source, 1) ?: return AppLog.w("microfone: o aparelho recusou 48 kHz")
        val channels = record.channelCount
        AppLog.i("microfone: ${if (raw) "sem tratamento" else "voz, sem ganho automático"}, $channels canal(is)")
        try {
            record.startRecording()
            val frames = RATE / 100
            val timestamp = AudioTimestamp()
            var position = 0L
            while (running) {
                val pcm = ByteArray(frames * 2 * channels)
                val read = record.read(pcm, 0, pcm.size)
                if (read != pcm.size) {
                    if (read < 0) return AppLog.w("microfone: erro de leitura $read")
                    continue
                }
                val captureUs =
                    if (record.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_BOOTTIME) == AudioRecord.SUCCESS) {
                        timestamp.nanoTime / 1000 + (position - timestamp.framePosition) * 1_000_000 / RATE
                    } else {
                        ClockSync.nowUs() - frames * 1_000_000L / RATE
                    }
                position += frames
                var loudest = peak
                for (i in pcm.indices step 2) {
                    val sample = abs(((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)))
                    if (sample > loudest) loudest = sample
                }
                peak = loudest
                onChunk(pcm, channels, captureUs)
            }
        } finally {
            record.release()
        }
    }

    companion object {
        const val RATE = 48_000
        const val SILENCE_DB = -90
    }
}
