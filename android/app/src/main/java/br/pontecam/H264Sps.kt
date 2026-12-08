package br.pontecam

import java.io.ByteArrayOutputStream

/** Lê o SPS do H.264 até o VUI e liga pic_struct_present_flag (ITU-T H.264, 7.3.2.1 e E.1). */
object H264Sps {

    /** Tamanhos de campos que o pic_timing precisa repetir. */
    data class Timing(
        val cpbDelayBits: Int = 0,
        val dpbDelayBits: Int = 0,
        // Sem parâmetros HRD, o padrão assume 24 bits.
        val timeOffsetBits: Int = 24,
    )

    class Patched(val nal: ByteArray, val timing: Timing)

    fun withPicStruct(nal: ByteArray): Patched {
        val rbsp = Bitstream.unescape(nal.copyOfRange(1, nal.size))
        val bits = Reader(rbsp)

        val profile = bits.u(8)
        bits.u(16) // restrições e nível
        bits.ue()  // seq_parameter_set_id
        if (profile in setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)) {
            val chroma = bits.ue()
            if (chroma == 3) bits.u(1)
            bits.ue()
            bits.ue()
            bits.u(1)
            if (bits.u(1) == 1) {
                for (i in 0 until if (chroma != 3) 8 else 12) {
                    if (bits.u(1) == 1) bits.scalingList(if (i < 6) 16 else 64)
                }
            }
        }
        bits.ue() // log2_max_frame_num_minus4
        when (bits.ue()) { // pic_order_cnt_type
            0 -> bits.ue()
            1 -> {
                bits.u(1)
                bits.se()
                bits.se()
                repeat(bits.ue()) { bits.se() }
            }
        }
        bits.ue() // max_num_ref_frames
        bits.u(1)
        bits.ue() // largura
        bits.ue() // altura
        if (bits.u(1) == 0) bits.u(1) // frame_mbs_only_flag
        bits.u(1)
        if (bits.u(1) == 1) repeat(4) { bits.ue() } // recorte

        val vuiFlag = bits.position
        if (bits.u(1) == 0) {
            // Sem VUI: escreve um mínimo, só com pic_struct_present_flag.
            val out = BitWriter()
            for (i in 0 until vuiFlag) out.put(bits.at(i), 1)
            out.put(1, 1)          // vui_parameters_present_flag
            out.put(0, 7)          // proporção, overscan, sinal, croma, tempo e os dois HRD
            out.put(1, 1)          // pic_struct_present_flag
            out.put(0, 1)          // bitstream_restriction_flag
            return Patched(rebuild(nal[0], out.align()), Timing())
        }
        if (bits.u(1) == 1 && bits.u(8) == 255) bits.u(32) // proporção do pixel
        if (bits.u(1) == 1) bits.u(1)                      // overscan
        if (bits.u(1) == 1) {                              // sinal de vídeo
            bits.u(4)
            if (bits.u(1) == 1) bits.u(24)
        }
        if (bits.u(1) == 1) {                              // posição do croma
            bits.ue()
            bits.ue()
        }
        if (bits.u(1) == 1) {                              // timing_info
            bits.u(32)
            bits.u(32)
            bits.u(1)
        }
        var timing = Timing()
        var hrd = false
        repeat(2) { // HRD NAL e VCL
            if (bits.u(1) == 1) {
                hrd = true
                val count = bits.ue() + 1
                bits.u(8)
                repeat(count) {
                    bits.ue()
                    bits.ue()
                    bits.u(1)
                }
                bits.u(5)
                timing = Timing(bits.u(5) + 1, bits.u(5) + 1, bits.u(5))
            }
        }
        if (hrd) bits.u(1) // low_delay_hrd_flag
        val patched = rbsp.copyOf()
        val flag = bits.position
        patched[flag / 8] = (patched[flag / 8].toInt() or (0x80 ushr (flag % 8))).toByte()
        return Patched(rebuild(nal[0], patched), timing)
    }

    private fun rebuild(header: Byte, rbsp: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(rbsp.size + 8)
        out.write(header.toInt())
        Bitstream.escape(rbsp, out)
        return out.toByteArray()
    }

    private class Reader(private val data: ByteArray) {
        var position = 0
            private set

        fun at(index: Int) = data[index / 8].toInt() ushr (7 - index % 8) and 1

        fun u(size: Int): Int {
            var value = 0L
            repeat(size) { value = (value shl 1) or at(position++).toLong() }
            return value.toInt()
        }

        fun ue(): Int {
            var zeros = 0
            while (u(1) == 0) require(++zeros < 32) { "SPS inválido" }
            return (1 shl zeros) - 1 + u(zeros)
        }

        fun se(): Int {
            val code = ue()
            return if (code % 2 == 0) -(code / 2) else (code + 1) / 2
        }

        fun scalingList(size: Int) {
            var last = 8
            var next = 8
            repeat(size) {
                if (next != 0) next = (last + se() + 256) % 256
                if (next != 0) last = next
            }
        }
    }
}
