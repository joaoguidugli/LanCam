package br.lancam

import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Código mostrado nas Propriedades da fonte no OBS (docs/protocolo-video.md, "Pareamento"). */
object Pairing {
    const val LENGTH = 12
    const val NONCE = 16

    /** O que foi digitado, sem hífens nem espaços. */
    fun normalize(typed: String) = typed.uppercase().filter { it.isLetterOrDigit() }

    fun nonce() = ByteArray(NONCE).also { SecureRandom().nextBytes(it) }

    /** HMAC-SHA256(código, rótulo + número do celular + número do PC). */
    fun proof(code: String, label: String, phone: ByteArray, pc: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(code.toByteArray(), "HmacSHA256"))
            update(label.toByteArray())
            update(phone)
            update(pc)
            doFinal()
        }
}
