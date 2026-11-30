package app.ptgallery.crypto

import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import java.nio.ByteBuffer
import java.text.Normalizer
import javax.crypto.AEADBadTagException

/** The vault master key (VMK) and its random public identifier. */
class VaultKey(id: ByteArray, master: ByteArray) : AutoCloseable {
    private val idBytes = id.copyOf()
    private val masterBytes = master.copyOf()

    @Volatile
    private var destroyed = false

    init {
        require(idBytes.size == ID_BYTES && masterBytes.size == AesGcm.KEY_BYTES)
    }

    val id: ByteArray get() = idBytes.copyOf()

    /** Raw key export, only for sealing under a device key or a portable key slot. */
    fun exportMasterKey(): ByteArray = live().copyOf()

    /** Key-encryption key that wraps per-part data keys. */
    internal fun dataKeyWrappingKey(): ByteArray = Hkdf.derive(live(), "ptg/v1/dek-wrap", idBytes)

    fun copy(): VaultKey = VaultKey(idBytes, live())

    private fun live(): ByteArray {
        check(!destroyed) { "Vault key already destroyed" }
        return masterBytes
    }

    override fun close() {
        destroyed = true
        masterBytes.fill(0)
    }

    override fun toString(): String = "VaultKey(redacted)"

    companion object {
        const val ID_BYTES = 16

        fun generate(random: RandomSource = SecureRandomSource): VaultKey =
            VaultKey(random.nextBytes(ID_BYTES), random.nextBytes(AesGcm.KEY_BYTES))
    }
}

enum class SlotType(val id: Int) {
    PASSPHRASE(1),
    RECOVERY_KEY(2);

    companion object {
        fun of(id: Int): SlotType? = entries.firstOrNull { it.id == id }
    }
}

/**
 * A portable copy of the VMK, wrapped by a key derived from a user secret. Slots travel inside
 * every container header so that a backup can be opened on a new device with only that secret.
 * Everything in a slot is public; its strength is the secret's strength.
 */
class KeySlot(
    val type: SlotType,
    val kdf: Argon2Settings,
    val salt: ByteArray,
    val nonce: ByteArray,
    val wrappedKey: ByteArray,
) {
    companion object {
        const val WRAPPED_BYTES = AesGcm.KEY_BYTES + AesGcm.TAG_BYTES

        /** The recovery key has 160 bits of entropy, so it needs no slow KDF. */
        val NO_STRETCH = Argon2Settings(0, 0, 0)
    }
}

sealed interface RecoverySecret {
    class Passphrase(val text: String) : RecoverySecret {
        override fun toString() = "Passphrase(redacted)"
    }

    class Key(val bytes: ByteArray) : RecoverySecret {
        override fun toString() = "Key(redacted)"
    }
}

class KeySlots(
    private val kdf: PasswordKdf = Argon2id,
    private val random: RandomSource = SecureRandomSource,
) {
    fun passphraseSlot(vault: VaultKey, passphrase: String, settings: Argon2Settings): KeySlot {
        require(KdfLimits.isAcceptable(settings)) { "KDF parameters outside the accepted range" }
        val salt = random.nextBytes(KdfLimits.SALT_BYTES)
        val derived = kdf.derive(encodePassphrase(passphrase), salt, settings)
        return seal(vault, SlotType.PASSPHRASE, settings, salt, derived)
    }

    fun recoveryKeySlot(vault: VaultKey, recoveryKey: ByteArray): KeySlot {
        require(recoveryKey.size == RecoveryKey.KEY_BYTES)
        val salt = random.nextBytes(KdfLimits.SALT_BYTES)
        return seal(vault, SlotType.RECOVERY_KEY, KeySlot.NO_STRETCH, salt, recoveryKey.copyOf())
    }

    /** @throws AppException with [AppError.WrongRecoverySecret] if no slot opens. */
    fun unlock(vaultId: ByteArray, slots: List<KeySlot>, secret: RecoverySecret): VaultKey {
        val wanted = when (secret) {
            is RecoverySecret.Passphrase -> SlotType.PASSPHRASE
            is RecoverySecret.Key -> SlotType.RECOVERY_KEY
        }
        for (slot in slots.filter { it.type == wanted }) {
            val secretKey = when (secret) {
                is RecoverySecret.Passphrase -> {
                    if (!KdfLimits.isAcceptable(slot.kdf)) throw AppException(AppError.CorruptedData)
                    kdf.derive(encodePassphrase(secret.text), slot.salt, slot.kdf)
                }

                is RecoverySecret.Key -> secret.bytes.copyOf()
            }
            val wrappingKey = wrappingKey(secretKey, slot.salt)
            secretKey.fill(0)
            try {
                val master = AesGcm.open(wrappingKey, slot.nonce, slot.wrappedKey, aad(vaultId, slot.type, slot.kdf, slot.salt))
                return VaultKey(vaultId, master).also { master.fill(0) }
            } catch (_: AEADBadTagException) {
                // Try the next slot of the same type.
            } finally {
                wrappingKey.fill(0)
            }
        }
        throw AppException(AppError.WrongRecoverySecret)
    }

    private fun seal(vault: VaultKey, type: SlotType, settings: Argon2Settings, salt: ByteArray, secretKey: ByteArray): KeySlot {
        val wrappingKey = wrappingKey(secretKey, salt)
        val nonce = random.nextBytes(AesGcm.NONCE_BYTES)
        val master = vault.exportMasterKey()
        try {
            val wrapped = AesGcm.seal(wrappingKey, nonce, master, aad(vault.id, type, settings, salt))
            return KeySlot(type, settings, salt, nonce, wrapped)
        } finally {
            master.fill(0)
            wrappingKey.fill(0)
            secretKey.fill(0)
        }
    }

    private fun wrappingKey(secretKey: ByteArray, salt: ByteArray) = Hkdf.derive(secretKey, "ptg/v1/slot-wrap", salt)

    private fun aad(vaultId: ByteArray, type: SlotType, kdf: Argon2Settings, salt: ByteArray): ByteArray =
        ByteBuffer.allocate(4 + vaultId.size + 1 + 12 + salt.size)
            .put("PTGS".toByteArray(Charsets.US_ASCII))
            .put(vaultId)
            .put(type.id.toByte())
            .putInt(kdf.memoryKiB).putInt(kdf.iterations).putInt(kdf.parallelism)
            .put(salt)
            .array()

    /** NFKC so the same characters typed on different keyboards give the same bytes. */
    private fun encodePassphrase(passphrase: String): ByteArray =
        Normalizer.normalize(passphrase, Normalizer.Form.NFKC).toByteArray(Charsets.UTF_8)
}
