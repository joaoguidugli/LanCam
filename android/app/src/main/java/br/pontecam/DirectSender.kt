package br.pontecam

import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

/** Envio direto ao plugin do OBS por TCP (docs/protocolo-video.md), com reconexão. */
class DirectSender(
    private val host: String,
    private val port: Int,
    private val requestKeyFrame: () -> Unit,
    private val onState: (connected: Boolean, message: String) -> Unit,
) {
    private val queue = LinkedBlockingQueue<ByteArray>()
    @Volatile private var running = false
    @Volatile private var socket: Socket? = null
    @Volatile private var waitingKey = true
    private var worker: Thread? = null

    @Volatile var sent = 0L
        private set
    @Volatile var dropped = 0L
        private set

    fun start() {
        running = true
        worker = thread(name = "envio-direto") {
            while (running) {
                runCatching {
                    Socket().use { s ->
                        socket = s
                        s.tcpNoDelay = true
                        s.connect(InetSocketAddress(host, port), 2000)
                        val out = DataOutputStream(s.getOutputStream())
                        out.write("PCV1".toByteArray())
                        queue.clear()
                        waitingKey = true
                        requestKeyFrame()
                        onState(true, "Conectado ao plugin")
                        while (running) {
                            val frame = queue.take()
                            out.writeInt(frame.size)
                            out.write(frame)
                            out.flush()
                            sent++
                        }
                    }
                }.onFailure {
                    if (running) onState(false, "Sem conexão com o plugin (${it.message}). Tentando de novo…")
                }
                socket = null
                if (running) runCatching { Thread.sleep(1000) }
            }
        }
    }

    fun send(frame: ByteArray, isKey: Boolean) {
        if (socket?.isConnected != true) return
        // Fila cheia: a rede não acompanha. Descarta até o próximo quadro-chave.
        if (queue.size > 3) {
            dropped += queue.size
            queue.clear()
            waitingKey = true
            requestKeyFrame()
        }
        if (waitingKey && !isKey) {
            dropped++
            return
        }
        waitingKey = false
        queue.offer(frame)
    }

    fun stop() {
        running = false
        runCatching { socket?.close() }
        worker?.interrupt()
    }
}
