package br.pontecam

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import kotlin.concurrent.thread

/** Ligação com o plugin do OBS por TCP, nos dois sentidos (docs/protocolo-video.md). */
class DirectSender(
    private val host: String,
    private val port: Int,
    private val hello: () -> String,
    private val requestKeyFrame: () -> Unit,
    private val status: () -> String,
    private val onTally: (Int) -> Unit,
    private val onCommand: (String) -> Unit,
    private val onState: (connected: Boolean, message: String) -> Unit,
) {
    private val queue = LinkedBlockingQueue<Pair<Int, ByteArray>>()   // tipo e conteúdo
    @Volatile private var running = false
    @Volatile private var socket: Socket? = null
    @Volatile private var waitingKey = true
    private var worker: Thread? = null
    @Volatile private var nextStatus = 0L      // quando mandar o próximo estado (System.nanoTime)
    @Volatile private var writingSince = 0L    // escrita em andamento (System.nanoTime), 0 se não há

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
                        watchWrites(s)
                        queue.clear()
                        waitingKey = true
                        requestKeyFrame()
                        onState(true, "Conectado ao plugin")
                        nextStatus = 0L
                        while (running) {
                            // Em espera não há quadros: o estado sai mesmo com a fila vazia.
                            queue.poll(500, TimeUnit.MILLISECONDS)?.let { (type, payload) ->
                                write(out, type, payload)
                                if (type == VIDEO) sent++
                            }
                            // O estado do aparelho vai de carona, a cada 2 s.
                            if (System.nanoTime() >= nextStatus) {
                                nextStatus = System.nanoTime() + 2_000_000_000L
                                write(out, STATUS, status().toByteArray())
                            }
                        }
                    }
                }.onFailure {
                    if (running) onState(false, "Sem conexão com o plugin (${it.message}). Tentando de novo…")
                }
                socket = null
                onTally(TALLY_OFF) // sem conexão não se sabe se está no ar
                if (running) runCatching { Thread.sleep(1000) }
            }
        }
    }

    private fun write(out: DataOutputStream, type: Int, payload: ByteArray) {
        writingSince = System.nanoTime()
        out.writeInt(payload.size + 1)
        out.writeByte(type)
        out.write(payload)
        out.flush()
        writingSince = 0L
    }

    /** Se a rede some, a escrita pode ficar presa por minutos: fecha a conexão para tentar outra. */
    private fun watchWrites(s: Socket) {
        writingSince = 0L
        thread(name = "vigia-envio") {
            while (running && !s.isClosed) {
                Thread.sleep(1000)
                val since = writingSince
                if (since != 0L && System.nanoTime() - since > 5_000_000_000L) {
                    AppLog.w("envio parado há 5 s: reconectando")
                    runCatching { s.close() }
                }
            }
        }
    }

    /** Mensagens do PC: resposta do plugin, tally e comandos. */
    private fun listen(s: Socket) {
        thread(name = "recebe-plugin") {
            runCatching {
                val input = DataInputStream(s.getInputStream())
                var tally = -1
                while (running) {
                    val size = input.readInt()
                    if (size < 1 || size > 65536) break
                    val type = input.readUnsignedByte()
                    val payload = ByteArray(size - 1).also { input.readFully(it) }
                    if (type == WELCOME) {
                        AppLog.i("plugin: ${String(payload)}")
                        // O plugin que manda sinal de vida permite tratar o silêncio como queda.
                        if (JSONObject(String(payload)).has("pulso")) s.soTimeout = 7000
                    }
                    if (type == COMMAND && running) {
                        onCommand(String(payload))
                        // O painel vê o efeito logo, sem esperar os 2 s.
                        nextStatus = System.nanoTime() + 200_000_000L
                    }
                    // O tally se repete como sinal de vida; só a mudança interessa.
                    if (type == TALLY && payload.size == 1 && running && payload[0].toInt() != tally) {
                        tally = payload[0].toInt()
                        AppLog.i("tally=$tally")
                        onTally(tally)
                    }
                }
            }.onFailure {
                if (running && it is SocketTimeoutException) AppLog.w("plugin em silêncio: reconectando")
            }
            runCatching { s.close() }
        }
    }

    fun send(frame: ByteArray, isKey: Boolean) {
        if (socket?.isConnected != true) return
        // Fila cheia: a rede não acompanha. Descarta até o próximo quadro-chave.
        val waiting = queue.count { it.first == VIDEO }
        if (waiting > 3) {
            dropped += waiting
            queue.removeIf { it.first == VIDEO }
            waitingKey = true
            requestKeyFrame()
        }
        if (waitingKey && !isKey) {
            dropped++
            return
        }
        waitingKey = false
        queue.offer(VIDEO to frame)
    }

    /** Um bloco de som: hora de captura no relógio do PC (0 sem sincronia), canais e PCM. */
    fun sendAudio(pcm: ByteArray, channels: Int, capturePcUs: Long) {
        if (socket?.isConnected != true) return
        if (queue.size > 100) return   // um segundo atrasado: a rede parou
        val payload = ByteBuffer.allocate(9 + pcm.size).putLong(capturePcUs).put(channels.toByte()).put(pcm)
        queue.offer(AUDIO to payload.array())
    }

    fun stop() {
        running = false
        runCatching { socket?.close() }
        worker?.interrupt()
    }

    companion object {
        const val TALLY_OFF = 0
        const val TALLY_PREVIEW = 1
        const val TALLY_PROGRAM = 2

        private const val HELLO = 1
        private const val VIDEO = 2
        private const val STATUS = 3
        private const val AUDIO = 4
        private const val WELCOME = 0x81
        private const val TALLY = 0x82
        private const val COMMAND = 0x83
    }
}
