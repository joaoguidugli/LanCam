package br.pontecam

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.TimeZone
import kotlin.math.abs

/** Timecode SMPTE de um quadro: hora do dia, 30 fps, non-drop. */
data class Timecode(val hours: Int, val minutes: Int, val seconds: Int, val frames: Int) {
    override fun toString() = "%02d:%02d:%02d:%02d".format(hours, minutes, seconds, frames)
}

/**
 * Conta os quadros pelo relógio da câmera, para o timecode não repetir nem pular números por
 * oscilação do relógio, e só reancora quando se afasta mais de um quadro da hora do dia.
 */
class TimecodeClock(private val fps: Int) {
    private var anchorIndex = 0L
    private var anchorSensorUs = -1L

    fun next(sensorUs: Long, captureUtcUs: Long): Timecode {
        val localUs = captureUtcUs + TimeZone.getDefault().getOffset(captureUtcUs / 1000) * 1000L
        val clockIndex = Math.floorMod(localUs, DAY_US) * fps / 1_000_000
        var index = anchorIndex + ((sensorUs - anchorSensorUs) * fps + 500_000) / 1_000_000
        if (anchorSensorUs < 0 || abs(index - clockIndex) > 1) {
            anchorIndex = clockIndex
            anchorSensorUs = sensorUs
            index = clockIndex
        }
        val total = index / fps
        return Timecode(
            (total / 3600 % 24).toInt(), (total / 60 % 60).toInt(), (total % 60).toInt(),
            (index % fps).toInt(),
        )
    }

    private companion object {
        const val DAY_US = 86_400_000_000L
    }
}

/** SEI de prefixo HEVC com o timecode padrão e a hora de captura (docs/protocolo-tempo.md). */
object TimeSei {

    /** Identifica os dados da PonteCam dentro do SEI "user data unregistered". */
    private val UUID = "PonteCam-tempo-1".toByteArray()

    fun build(
        tc: Timecode, frame: Int, monoUs: Long, utcUs: Long, pcUs: Long, rttUs: Long, encodedUs: Long,
    ): ByteArray {
        val data = ByteBuffer.allocate(16 + 36)
            .put(UUID)
            .putInt(frame)
            .putLong(monoUs)
            .putLong(utcUs)
            .putLong(pcUs)
            .putInt(rttUs.toInt())
            .putInt(encodedUs.toInt())
            .array()
        val timeCode = timeCodePayload(tc)

        val rbsp = ByteArrayOutputStream(80).apply {
            write(136); write(timeCode.size); write(timeCode) // time_code
            write(5); write(data.size); write(data)           // user_data_unregistered
            write(0x80)
        }.toByteArray()

        val out = ByteArrayOutputStream(96)
        out.write(byteArrayOf(0, 0, 0, 1, 0x4E, 0x01))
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
        return out.toByteArray()
    }

    /** Sintaxe time_code() da ITU-T H.265, D.2.27. */
    private fun timeCodePayload(tc: Timecode): ByteArray {
        var bits = 0L
        var count = 0
        fun put(value: Int, size: Int) {
            bits = (bits shl size) or value.toLong()
            count += size
        }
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
        if (count % 8 != 0) {
            put(1, 1)
            put(0, (8 - count % 8) % 8)
        }
        return ByteArray(count / 8) { (bits ushr (count - 8 * (it + 1))).toByte() }
    }
}
