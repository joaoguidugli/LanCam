package br.pontecam

import android.media.MediaFormat
import java.io.ByteArrayOutputStream

/**
 * Tudo que muda de um codec para outro: parâmetros do fluxo e o SEI que leva o timecode SMPTE
 * e a hora de captura (docs/protocolo-tempo.md). Os NALs ficam em Annex-B.
 */
abstract class Bitstream {
    /** Parâmetros em Annex-B, enviados antes de cada quadro-chave. */
    var parameterSets = ByteArray(0)
        protected set

    /** Os mesmos parâmetros, sem códigos de início, como a biblioteca SRT pede. */
    var sps: ByteArray? = null
        protected set
    var pps: ByteArray? = null
        protected set
    var vps: ByteArray? = null
        protected set

    abstract fun configure(format: MediaFormat)

    /** NAL de SEI completo, pronto para ir antes do quadro. */
    abstract fun sei(tc: Timecode, userData: ByteArray): ByteArray

    /** Tira do quadro parâmetros que o codificador repita, para não anular os nossos. */
    open fun clean(frame: ByteArray): ByteArray = frame

    companion object {
        fun of(codec: Codec): Bitstream = if (codec == Codec.HEVC) HevcStream() else H264Stream()

        val START = byteArrayOf(0, 0, 0, 1)

        fun csd(format: MediaFormat, key: String): ByteArray {
            val buffer = format.getByteBuffer(key)?.duplicate() ?: return ByteArray(0)
            return ByteArray(buffer.remaining()).also { buffer.get(it) }
        }

        /** Separa um bloco Annex-B em unidades NAL, sem os códigos de início. */
        fun split(bytes: ByteArray): List<ByteArray> {
            val starts = (0..bytes.size - 3).filter {
                bytes[it] == 0.toByte() && bytes[it + 1] == 0.toByte() && bytes[it + 2] == 1.toByte()
            }
            return starts.mapIndexed { i, start ->
                var end = starts.getOrNull(i + 1) ?: bytes.size
                while (end > start + 3 && bytes[end - 1] == 0.toByte()) end--
                bytes.copyOfRange(start + 3, end)
            }
        }

        /** Insere os bytes de prevenção de emulação exigidos pelos dois padrões. */
        fun escape(rbsp: ByteArray, out: ByteArrayOutputStream) {
            var zeros = 0
            for (b in rbsp) {
                val v = b.toInt() and 0xFF
                if (zeros >= 2 && v <= 3) {
                    out.write(3)
                    zeros = 0
                }
                out.write(v)
                zeros = if (v == 0) zeros + 1 else 0
            }
        }

        fun unescape(data: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(data.size)
            var zeros = 0
            for (b in data) {
                if (zeros >= 2 && b == 3.toByte()) {
                    zeros = 0
                    continue
                }
                out.write(b.toInt())
                zeros = if (b == 0.toByte()) zeros + 1 else 0
            }
            return out.toByteArray()
        }

        /** NAL de SEI: cabeçalho do codec e mensagens (tipo, conteúdo). */
        fun seiNal(header: ByteArray, vararg messages: Pair<Int, ByteArray>): ByteArray {
            val rbsp = ByteArrayOutputStream(96)
            for ((type, payload) in messages) {
                rbsp.write(type)
                rbsp.write(payload.size) // sempre menor que 255 aqui
                rbsp.write(payload)
            }
            rbsp.write(0x80)
            val out = ByteArrayOutputStream(112)
            out.write(START)
            out.write(header)
            escape(rbsp.toByteArray(), out)
            return out.toByteArray()
        }
    }
}

/** Escreve campos de bits e alinha ao byte como o SEI exige. */
class BitWriter {
    private val bytes = ByteArrayOutputStream()
    private var current = 0
    var count = 0
        private set

    fun put(value: Long, size: Int) {
        for (i in size - 1 downTo 0) {
            current = (current shl 1) or ((value ushr i).toInt() and 1)
            if (++count % 8 == 0) {
                bytes.write(current)
                current = 0
            }
        }
    }

    fun put(value: Int, size: Int) = put(value.toLong(), size)

    /** Um bit 1 e zeros até o fim do byte, se ainda não estiver alinhado. */
    fun align(): ByteArray {
        if (count % 8 != 0) {
            put(1, 1)
            while (count % 8 != 0) put(0, 1)
        }
        return bytes.toByteArray()
    }
}

class HevcStream : Bitstream() {
    override fun configure(format: MediaFormat) {
        parameterSets = csd(format, "csd-0")
        val nals = split(parameterSets)
        fun ofType(type: Int) = nals.firstOrNull { (it[0].toInt() shr 1 and 0x3F) == type }
        vps = ofType(32)
        sps = ofType(33)
        pps = ofType(34)
    }

    // SEI de prefixo (tipo 39) com time_code e user_data_unregistered.
    override fun sei(tc: Timecode, userData: ByteArray) =
        seiNal(byteArrayOf(0x4E, 0x01), 136 to timeCode(tc), 5 to userData)

    /** Sintaxe time_code() da ITU-T H.265, D.2.27. */
    private fun timeCode(tc: Timecode) = BitWriter().apply {
        put(1, 2)            // num_clock_ts
        put(1, 1)            // clock_timestamp_flag
        put(0, 1)            // units_field_based_flag
        put(0, 5)            // counting_type: non-drop
        put(1, 1)            // full_timestamp_flag
        put(0, 1)            // discontinuity_flag
        put(0, 1)            // cnt_dropped_flag
        put(tc.frames, 9)
        put(tc.seconds, 6)
        put(tc.minutes, 6)
        put(tc.hours, 5)
        put(0, 5)            // time_offset_length
    }.align()
}

/**
 * No H.264 o timecode vai no pic_timing, que só vale se o SPS declarar pic_struct_present_flag.
 * Os codificadores do Android não declaram, então o SPS é ajustado aqui.
 */
class H264Stream : Bitstream() {
    private var timing = H264Sps.Timing()

    override fun configure(format: MediaFormat) {
        val nals = split(csd(format, "csd-0") + csd(format, "csd-1"))
        val originalSps = nals.firstOrNull { (it[0].toInt() and 0x1F) == 7 } ?: return
        val picture = nals.firstOrNull { (it[0].toInt() and 0x1F) == 8 } ?: return
        val patched = H264Sps.withPicStruct(originalSps)
        timing = patched.timing
        sps = patched.nal
        pps = picture
        parameterSets = START + patched.nal + START + picture
    }

    override fun sei(tc: Timecode, userData: ByteArray) =
        seiNal(byteArrayOf(0x06), 1 to picTiming(tc), 5 to userData)

    /** Sintaxe pic_timing() da ITU-T H.264, D.1.3. */
    private fun picTiming(tc: Timecode) = BitWriter().apply {
        // Só existem se o codificador declarar parâmetros HRD.
        put(0, timing.cpbDelayBits)
        put(0, timing.dpbDelayBits)
        put(0, 4)            // pic_struct: quadro progressivo
        put(1, 1)            // clock_timestamp_flag
        put(0, 2)            // ct_type: progressivo
        put(0, 1)            // nuit_field_based_flag
        put(0, 5)            // counting_type: non-drop
        put(1, 1)            // full_timestamp_flag
        put(0, 1)            // discontinuity_flag
        put(0, 1)            // cnt_dropped_flag
        put(tc.frames, 8)
        put(tc.seconds, 6)
        put(tc.minutes, 6)
        put(tc.hours, 5)
        put(0, timing.timeOffsetBits)
    }.align()

    override fun clean(frame: ByteArray): ByteArray {
        // Só olha o começo: SPS e PPS, se repetidos, vêm antes do primeiro quadro.
        if (frame.size < 5) return frame
        val first = if (frame[2] == 1.toByte()) 3 else 4
        val type = frame[first].toInt() and 0x1F
        if (type != 7 && type != 8) return frame
        val out = ByteArrayOutputStream(frame.size)
        for (nal in split(frame)) {
            val t = nal[0].toInt() and 0x1F
            if (t == 7 || t == 8) continue
            out.write(START)
            out.write(nal)
        }
        return out.toByteArray()
    }
}
