package br.lancam

import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.PixelCopy
import android.view.SurfaceView
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.net.Inet4Address
import java.net.NetworkInterface

/** O que o QR do painel do OBS traz: `LANCAM1|número|código|endereço,endereço`. */
data class PairingInfo(val camera: Int, val code: String, val addresses: List<String>) {

    /** O endereço do PC que está na mesma rede do celular; sem nenhum, o primeiro. */
    fun host(): String {
        val own = runCatching {
            NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
                .flatMap { it.interfaceAddresses }
                .mapNotNull { entry -> (entry.address as? Inet4Address)?.let { it.address to entry.networkPrefixLength.toInt() } }
        }.getOrDefault(emptyList())
        return addresses.firstOrNull { address ->
            val other = address.split('.').map { it.toInt().toByte() }.toByteArray()
            own.any { (mine, prefix) -> prefix in 1..32 && number(mine) ushr (32 - prefix) == number(other) ushr (32 - prefix) }
        } ?: addresses.first()
    }

    private fun number(ip: ByteArray) = ip.fold(0L) { sum, byte -> (sum shl 8) or (byte.toLong() and 0xFF) }

    companion object {
        private val IPV4 = Regex("""((25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(25[0-5]|2[0-4]\d|1?\d?\d)""")

        /** Nulo se o texto não for um QR de pareamento. */
        fun parse(text: String): PairingInfo? {
            val parts = text.split('|')
            if (parts.size != 4 || parts[0] != "LANCAM1") return null
            val camera = parts[1].toIntOrNull()?.takeIf { it in 1..8 } ?: return null
            val code = Pairing.normalize(parts[2]).takeIf { it.length == Pairing.LENGTH } ?: return null
            val addresses = parts[3].split(',').filter { IPV4.matches(it) }
            return if (addresses.isEmpty()) null else PairingInfo(camera, code, addresses)
        }
    }
}

/** Procura o QR de pareamento na própria prévia, sem mexer na câmera nem no que é enviado. */
class QrScanner(private val view: SurfaceView) {
    private var worker: HandlerThread? = null
    private var round = 0   // uma busca nova ou cancelada abandona a anterior
    private var tall = false

    fun start(onFound: (PairingInfo) -> Unit, onOther: () -> Unit, onTimeout: () -> Unit) {
        stop()
        val thread = HandlerThread("leitor-qr").apply { start() }
        worker = thread
        look(round, Handler(thread.looper), SystemClock.uptimeMillis() + 60_000, onFound, onOther, onTimeout)
    }


    fun stop() {
        round++
        worker?.quitSafely()
        worker = null
    }

    private fun look(
        mine: Int, handler: Handler, until: Long,
        onFound: (PairingInfo) -> Unit, onOther: () -> Unit, onTimeout: () -> Unit,
    ) {
        if (mine != round) return
        if (SystemClock.uptimeMillis() > until) {
            stop()
            return onTimeout()
        }
        fun again() = view.postDelayed({ look(mine, handler, until, onFound, onOther, onTimeout) }, 250)
        if (!view.holder.surface.isValid || view.width == 0) {
            again()
            return
        }
        // Conforme o aparelho, a cópia da prévia vem na orientação do sensor, e pedi-la deitada a
        // achata (no G86, o QR ficava três vezes mais largo que alto). Alterna entre as duas formas:
        // uma delas sai sem distorção, e para o QR não importa estar girado.
        tall = !tall
        val long = minOf(view.width, 960)
        val short = long * view.height / view.width
        val bitmap = Bitmap.createBitmap(if (tall) short else long, if (tall) long else short, Bitmap.Config.ARGB_8888)
        runCatching {
            PixelCopy.request(view, bitmap, { result ->
                val text = if (result == PixelCopy.SUCCESS) decode(bitmap) else null
                val info = text?.let(PairingInfo::parse)
                view.post {
                    if (mine != round) return@post
                    if (info == null) {
                        if (text != null) onOther()
                        again()
                    } else {
                        stop()
                        onFound(info)
                    }
                }
            }, handler)
        }.onFailure { again() }
    }

    /**
     * O brilho da tela do PC estoura na câmera e afina as partes pretas do QR, a ponto de os
     * quadrados dos cantos não serem reconhecidos. Por isso, se a imagem como veio não ler, tenta de
     * novo engrossando o preto um ponto de cada vez.
     */
    private fun decode(bitmap: Bitmap): String? {
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        var gray = ByteArray(pixels.size) { i ->
            val p = pixels[i]
            ((((p shr 16) and 0xFF) + 2 * ((p shr 8) and 0xFF) + (p and 0xFF)) / 4).toByte()
        }
        repeat(4) { step ->
            if (step > 0) gray = thicken(gray, width, height)
            val source = PlanarYUVLuminanceSource(gray, width, height, 0, 0, width, height, false)
            runCatching {
                QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source)), mapOf(DecodeHintType.TRY_HARDER to true)).text
            }.onSuccess { return it }
        }
        return null
    }

    /** Cada ponto vira o mais escuro entre ele e os quatro vizinhos. */
    private fun thicken(source: ByteArray, width: Int, height: Int): ByteArray {
        val out = source.copyOf()
        for (y in 1 until height - 1) {
            for (x in 1 until width - 1) {
                val i = y * width + x
                var darkest = source[i].toInt() and 0xFF
                darkest = minOf(darkest, source[i - 1].toInt() and 0xFF, source[i + 1].toInt() and 0xFF)
                darkest = minOf(darkest, source[i - width].toInt() and 0xFF, source[i + width].toInt() and 0xFF)
                out[i] = darkest.toByte()
            }
        }
        return out
    }
}
