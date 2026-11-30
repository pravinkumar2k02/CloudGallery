package app.ptgallery.data.security

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import androidx.annotation.RequiresApi
import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Seals small secrets under a key that never leaves this device. */
interface DeviceCipher {
    fun seal(plaintext: ByteArray, aad: ByteArray): ByteArray

    /** @throws AppException [AppError.KeystoreKeyInvalidated] if the key is gone or does not match. */
    fun open(sealed: ByteArray, aad: ByteArray): ByteArray
}

enum class KeyBacking { STRONGBOX, TRUSTED_HARDWARE, SOFTWARE, UNKNOWN }

/** AES-256-GCM key in Android Keystore. Keystore itself chooses a fresh IV for every seal. */
class KeystoreCipher(private val alias: String) : DeviceCipher {

    override fun seal(plaintext: ByteArray, aad: ByteArray): ByteArray = guarded {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
        cipher.updateAAD(aad)
        val encrypted = cipher.doFinal(plaintext)
        val iv = cipher.iv
        byteArrayOf(iv.size.toByte()) + iv + encrypted
    }

    override fun open(sealed: ByteArray, aad: ByteArray): ByteArray = guarded {
        val ivLength = sealed.firstOrNull()?.toInt() ?: throw AppException(AppError.KeystoreKeyInvalidated)
        if (ivLength !in 12..16 || sealed.size <= 1 + ivLength) throw AppException(AppError.KeystoreKeyInvalidated)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(create = false), GCMParameterSpec(128, sealed, 1, ivLength))
        cipher.updateAAD(aad)
        cipher.doFinal(sealed, 1 + ivLength, sealed.size - 1 - ivLength)
    }

    fun delete() {
        KeyStores.android().deleteEntry(alias)
    }

    fun backing(): KeyBacking = KeyStores.backingOf(alias)

    @Synchronized
    private fun key(create: Boolean): SecretKey {
        KeyStores.android().getKey(alias, null)?.let { return it as SecretKey }
        // A missing key while data exists means it was wiped; never silently make a new one to decrypt.
        if (!create) throw AppException(AppError.KeystoreKeyInvalidated)
        return KeyStores.generate(alias) {}
    }

    private inline fun <T> guarded(block: () -> T): T = try {
        block()
    } catch (e: GeneralSecurityException) {
        throw AppException(AppError.KeystoreKeyInvalidated, e)
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}

object KeyStores {
    private const val PROVIDER = "AndroidKeyStore"

    fun android(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    /** Generates in StrongBox when the device has one, otherwise in the default (usually TEE) keystore. */
    fun generate(alias: String, configure: KeyGenParameterSpec.Builder.() -> Unit): SecretKey {
        fun spec(strongBox: Boolean) = KeyGenParameterSpec.Builder(
            alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .apply {
                configure()
                if (strongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) setIsStrongBoxBacked(true)
            }
            .build()

        fun create(strongBox: Boolean): SecretKey =
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run {
                init(spec(strongBox))
                generateKey()
            }

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) createPreferringStrongBox(::create) else create(false)
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun createPreferringStrongBox(create: (Boolean) -> SecretKey): SecretKey = try {
        create(true)
    } catch (_: StrongBoxUnavailableException) {
        create(false)
    }

    fun backingOf(alias: String): KeyBacking = runCatching {
        val key = android().getKey(alias, null) as? SecretKey ?: return KeyBacking.UNKNOWN
        val factory = javax.crypto.SecretKeyFactory.getInstance(key.algorithm, PROVIDER)
        val info = factory.getKeySpec(key, android.security.keystore.KeyInfo::class.java)
            as android.security.keystore.KeyInfo
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            when (info.securityLevel) {
                KeyProperties.SECURITY_LEVEL_STRONGBOX -> KeyBacking.STRONGBOX
                KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT,
                KeyProperties.SECURITY_LEVEL_UNKNOWN_SECURE,
                -> KeyBacking.TRUSTED_HARDWARE

                KeyProperties.SECURITY_LEVEL_SOFTWARE -> KeyBacking.SOFTWARE
                else -> KeyBacking.UNKNOWN
            }
        } else {
            @Suppress("DEPRECATION")
            if (info.isInsideSecureHardware) KeyBacking.TRUSTED_HARDWARE else KeyBacking.SOFTWARE
        }
    }.getOrDefault(KeyBacking.UNKNOWN)
}
