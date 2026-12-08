package br.pontecam

import android.util.Log
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

/** Ligação com o plugin do OBS por TCP, nos dois sentidos (docs/protocolo-video.md). */
class DirectSender(
    private val host: String,
    private val port: Int,
    private val hello: () -> String,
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
                        out.write("PCV2".toByteArray())
                        write(out, HELLO, hello().toByteArray())
                        listen(s)
                        queue.clear()
                        waitingKey = true
                        requestKeyFrame()
                        onState(true, "Conectado ao plugin")
                        while (running) {
                            write(out, VIDEO, queue.take())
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

    private fun write(out: DataOutputStream, type: Int, payload: ByteArray) {
        out.writeInt(payload.size + 1)
        out.writeByte(type)
        out.write(payload)
        out.flush()
    }

    /** Mensagens do PC. Hoje só a apresentação do plugin; os comandos entram por aqui. */
    private fun listen(s: Socket) {
        thread(name = "recebe-plugin") {
            runCatching {
                val input = DataInputStream(s.getInputStream())
                while (running) {
                    val size = input.readInt()
                    if (size < 1 || size > 65536) break
                    val type = input.readUnsignedByte()
                    val payload = ByteArray(size - 1).also { input.readFully(it) }
                    if (type == WELCOME) Log.i("PonteCam", "plugin: ${String(payload)}")
                }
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

    private companion object {
        const val HELLO = 1
        const val VIDEO = 2
        const val WELCOME = 0x81
    }
}
