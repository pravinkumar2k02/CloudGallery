package app.ptgallery.crypto

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

fun interface RandomSource {
    fun nextBytes(count: Int): ByteArray
}

object SecureRandomSource : RandomSource {
    private val random = SecureRandom()
    override fun nextBytes(count: Int): ByteArray = ByteArray(count).also(random::nextBytes)
}

/** AES-256-GCM with a 96-bit nonce and a 128-bit tag. Callers own nonce uniqueness. */
object AesGcm {
    const val KEY_BYTES = 32
    const val NONCE_BYTES = 12
    const val TAG_BYTES = 16
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    fun seal(key: ByteArray, nonce: ByteArray, plaintext: ByteArray, aad: ByteArray, length: Int = plaintext.size): ByteArray =
        cipher(Cipher.ENCRYPT_MODE, key, nonce, aad).doFinal(plaintext, 0, length)

    /** @throws javax.crypto.AEADBadTagException when the key, nonce, data or AAD is wrong. */
    fun open(key: ByteArray, nonce: ByteArray, ciphertext: ByteArray, aad: ByteArray): ByteArray =
        cipher(Cipher.DECRYPT_MODE, key, nonce, aad).doFinal(ciphertext)

    private fun cipher(mode: Int, key: ByteArray, nonce: ByteArray, aad: ByteArray): Cipher {
        require(key.size == KEY_BYTES) { "AES-256 key required" }
        require(nonce.size == NONCE_BYTES) { "96-bit nonce required" }
        return Cipher.getInstance(TRANSFORMATION).apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, nonce))
            updateAAD(aad)
        }
    }
}

/** HKDF-SHA-256 (RFC 5869), used to give every purpose its own key. */
object Hkdf {
    private const val HASH_BYTES = 32

    fun derive(
        inputKey: ByteArray,
        info: String,
        salt: ByteArray = ByteArray(0),
        length: Int = AesGcm.KEY_BYTES,
    ): ByteArray = derive(inputKey, info.toByteArray(Charsets.US_ASCII), salt, length)

    fun derive(inputKey: ByteArray, info: ByteArray, salt: ByteArray, length: Int): ByteArray {
        require(length in 1..255 * HASH_BYTES)
        val pseudoRandomKey = hmac(if (salt.isEmpty()) ByteArray(HASH_BYTES) else salt, inputKey)
        val output = ByteArray(length)
        var block = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            block = hmac(pseudoRandomKey, block + info + byteArrayOf(counter.toByte()))
            val count = minOf(block.size, length - offset)
            block.copyInto(output, offset, 0, count)
            offset += count
            counter++
        }
        pseudoRandomKey.fill(0)
        return output
    }

    fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(data)
        }
}

internal fun sha256(vararg pieces: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").run {
        pieces.forEach(::update)
        digest()
    }
