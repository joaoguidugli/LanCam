package br.pontecam

import android.os.SystemClock
import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import kotlin.concurrent.thread

/** Estima a diferença entre o relógio do celular e o do PC (ver docs/protocolo-tempo.md). */
class ClockSync(private val host: String, private val port: Int = 9001) {

    data class Estimate(val offsetUs: Long, val rttUs: Long)

    @Volatile var estimate: Estimate? = null
        private set
    @Volatile private var running = true
    private var worker: Thread? = null

    fun start() {
        worker = thread(name = "clock-sync") {
            val samples = ArrayDeque<Estimate>()
            runCatching {
                DatagramSocket().use { socket ->
                    socket.soTimeout = 200
                    val address = InetAddress.getByName(host)
                    val reply = DatagramPacket(ByteArray(64), 64)
                    while (running) {
                        runCatching {
                            val t0 = nowUs()
                            val query = ByteBuffer.allocate(12).put("PCTQ".toByteArray()).putLong(t0).array()
                            socket.send(DatagramPacket(query, query.size, address, port))
                            socket.receive(reply)
                            val t1 = nowUs()
                            val data = ByteBuffer.wrap(reply.data, 0, reply.length)
                            val magic = ByteArray(4).also { data.get(it) }
                            if (String(magic) == "PCTR" && data.long == t0) {
                                samples.addLast(Estimate(data.long - (t0 + t1) / 2, t1 - t0))
                                if (samples.size > 40) samples.removeFirst()
                                estimate = samples.minByOrNull { it.rttUs }
                            }
                        }.onFailure { Log.w("PonteCam", "sincronia: $it") }
                        runCatching { Thread.sleep(250) }
                    }
                }
            }
        }
    }

    fun stop() {
        running = false
        worker?.interrupt()
    }

    companion object {
        fun nowUs(): Long = SystemClock.elapsedRealtimeNanos() / 1000
    }
}
