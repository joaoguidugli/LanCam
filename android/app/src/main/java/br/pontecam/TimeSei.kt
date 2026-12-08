package br.pontecam

import java.nio.ByteBuffer
import java.util.TimeZone
import kotlin.math.abs

/** Timecode SMPTE de um quadro: hora do dia, non-drop. */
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

/** Dados da PonteCam no SEI "user data unregistered", iguais em qualquer codec. */
object TimeSei {

    private val UUID = "PonteCam-tempo-1".toByteArray()

    fun userData(
        frame: Int, monoUs: Long, utcUs: Long, pcUs: Long, rttUs: Long, encodedUs: Long,
    ): ByteArray = ByteBuffer.allocate(16 + 36)
        .put(UUID)
        .putInt(frame)
        .putLong(monoUs)
        .putLong(utcUs)
        .putLong(pcUs)
        .putInt(rttUs.toInt())
        .putInt(encodedUs.toInt())
        .array()
}
