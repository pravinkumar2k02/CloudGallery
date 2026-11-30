package app.ptgallery.data.security

import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.common.io.hexToBytes
import app.ptgallery.common.io.toHex
import app.ptgallery.crypto.Argon2Settings
import app.ptgallery.crypto.KeySlot
import app.ptgallery.crypto.KeySlots
import app.ptgallery.crypto.RecoverySecret
import app.ptgallery.crypto.SlotType
import app.ptgallery.crypto.VaultKey
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

enum class ProtectionMode { DEVICE_BOUND, RECOVERABLE }

@Serializable
private data class SlotRecord(
    val type: Int,
    val memoryKiB: Int,
    val iterations: Int,
    val parallelism: Int,
    val salt: String,
    val nonce: String,
    val wrapped: String,
) {
    fun toSlot() = KeySlot(
        SlotType.of(type) ?: throw AppException(AppError.CorruptedData),
        Argon2Settings(memoryKiB, iterations, parallelism),
        salt.hexToBytes(), nonce.hexToBytes(), wrapped.hexToBytes(),
    )

    companion object {
        fun from(slot: KeySlot) = SlotRecord(
            slot.type.id, slot.kdf.memoryKiB, slot.kdf.iterations, slot.kdf.parallelism,
            slot.salt.toHex(), slot.nonce.toHex(), slot.wrappedKey.toHex(),
        )
    }
}

@Serializable
private data class VaultRecord(val vaultId: String, val mode: ProtectionMode, val slots: List<SlotRecord> = emptyList())

@Serializable
private data class VaultIndex(val active: String? = null, val vaults: List<VaultRecord> = emptyList())

data class VaultStatus(
    val activeVaultId: String? = null,
    val mode: ProtectionMode? = null,
    val hasRecoveryKey: Boolean = false,
    val kdf: Argon2Settings? = null,
) {
    val isConfigured: Boolean get() = activeVaultId != null
}

/** The active vault together with the portable slots that must accompany its ciphertext. */
class ActiveVault(val key: VaultKey, val slots: List<KeySlot>)

interface VaultProvider {
    /** @throws AppException [AppError.VaultLocked] or [AppError.KeystoreKeyInvalidated]. */
    fun activeVault(): ActiveVault

    /** The key for a given vault id, or null if this device has never unlocked it. */
    fun vaultFor(vaultId: String): VaultKey?

    /**
     * Opens a vault with the user's secret using slots read from remote ciphertext, and keeps it
     * (sealed by the device key) for later restores. Slow: call off the main thread.
     */
    fun unlockAndRemember(vaultId: ByteArray, slots: List<KeySlot>, secret: RecoverySecret): VaultKey
}

/**
 * Owns vault master keys. Passphrases and recovery keys are never stored: only the
 * Argon2id parameters, salts and the VMK wrapped under the derived keys.
 */
class VaultRepository(
    private val secrets: SecretStore,
    private val indexFile: File,
    private val keySlots: KeySlots = KeySlots(),
) : VaultProvider {
    private val json = Json { ignoreUnknownKeys = true }
    private val mutableStatus = MutableStateFlow(statusOf(load()))
    val status: StateFlow<VaultStatus> = mutableStatus.asStateFlow()

    override fun activeVault(): ActiveVault {
        val index = load()
        val record = index.vaults.firstOrNull { it.vaultId == index.active } ?: throw AppException(AppError.VaultLocked)
        val key = readSealedVault(record.vaultId) ?: throw AppException(AppError.VaultLocked)
        return ActiveVault(key, record.slots.map { it.toSlot() })
    }

    /**
     * A copy that the device key can no longer open counts as unknown, so that a restore asks
     * for the passphrase or recovery key and [unlockAndRemember] seals a fresh copy.
     */
    override fun vaultFor(vaultId: String): VaultKey? = try {
        readSealedVault(vaultId)
    } catch (e: AppException) {
        if (e.error != AppError.KeystoreKeyInvalidated) throw e
        null
    }

    private fun readSealedVault(vaultId: String): VaultKey? {
        val master = secrets.read(secretName(vaultId)) ?: return null
        return VaultKey(vaultId.hexToBytes(), master).also { master.fill(0) }
    }

    @Synchronized
    override fun unlockAndRemember(vaultId: ByteArray, slots: List<KeySlot>, secret: RecoverySecret): VaultKey {
        val vault = keySlots.unlock(vaultId, slots, secret)
        val id = vaultId.toHex()
        val index = load()
        storeMaster(vault)
        if (index.vaults.none { it.vaultId == id }) {
            val record = VaultRecord(id, ProtectionMode.RECOVERABLE, slots.map(SlotRecord::from))
            // With no vault of its own yet, this device continues the restored one.
            save(index.copy(active = index.active ?: id, vaults = index.vaults + record))
        }
        return vault
    }

    /** Mode A: the VMK exists only here, sealed by the device key. */
    @Synchronized
    fun createDeviceBound() {
        check(load().active == null) { "A vault already exists" }
        VaultKey.generate().use { vault ->
            storeMaster(vault)
            val id = vault.id.toHex()
            save(load().copy(active = id, vaults = load().vaults + VaultRecord(id, ProtectionMode.DEVICE_BOUND)))
        }
    }

    /**
     * Mode B: creates a vault, or adds portable slots to an existing one (upgrading Mode A,
     * or changing the passphrase). The master key itself never changes, so earlier uploads
     * stay readable through the newest catalog. Slow: call off the main thread.
     */
    @Synchronized
    fun setRecoverySecrets(passphrase: String, recoveryKey: ByteArray?, settings: Argon2Settings) {
        val index = load()
        val existing = index.vaults.firstOrNull { it.vaultId == index.active }
        // If the existing key can't be read this must fail, never quietly start a new vault.
        val vault = if (existing == null) {
            VaultKey.generate()
        } else {
            readSealedVault(existing.vaultId) ?: throw AppException(AppError.VaultLocked)
        }
        vault.use {
            val slots = buildList {
                add(keySlots.passphraseSlot(vault, passphrase, settings))
                if (recoveryKey != null) add(keySlots.recoveryKeySlot(vault, recoveryKey))
            }
            val id = vault.id.toHex()
            storeMaster(vault)
            val record = VaultRecord(id, ProtectionMode.RECOVERABLE, slots.map(SlotRecord::from))
            save(VaultIndex(active = id, vaults = index.vaults.filterNot { it.vaultId == id } + record))
        }
    }

    /** True when [secret] opens the active vault; used to re-confirm identity for sensitive changes. */
    fun verifySecret(secret: RecoverySecret): Boolean {
        val active = activeVault()
        return try {
            keySlots.unlock(active.key.id, active.slots, secret).close()
            true
        } catch (e: AppException) {
            if (e.error != AppError.WrongRecoverySecret) throw e
            false
        } finally {
            active.key.close()
        }
    }

    /** Forgets every key on this device. Device-bound backups become permanently unreadable. */
    @Synchronized
    fun eraseAll() {
        load().vaults.forEach { secrets.delete(secretName(it.vaultId)) }
        indexFile.delete()
        mutableStatus.value = VaultStatus()
    }

    private fun storeMaster(vault: VaultKey) {
        val master = vault.exportMasterKey()
        try {
            secrets.write(secretName(vault.id.toHex()), master)
        } finally {
            master.fill(0)
        }
    }

    private fun secretName(vaultId: String) = "vault_$vaultId"

    private fun load(): VaultIndex =
        if (indexFile.exists()) json.decodeFromString(VaultIndex.serializer(), indexFile.readText()) else VaultIndex()

    private fun save(index: VaultIndex) {
        SecretStore.writeAtomically(indexFile, json.encodeToString(VaultIndex.serializer(), index).toByteArray())
        mutableStatus.value = statusOf(index)
    }

    private fun statusOf(index: VaultIndex): VaultStatus {
        val record = index.vaults.firstOrNull { it.vaultId == index.active } ?: return VaultStatus()
        return VaultStatus(
            activeVaultId = record.vaultId,
            mode = record.mode,
            hasRecoveryKey = record.slots.any { it.type == SlotType.RECOVERY_KEY.id },
            kdf = record.slots.firstOrNull { it.type == SlotType.PASSPHRASE.id }
                ?.let { Argon2Settings(it.memoryKiB, it.iterations, it.parallelism) },
        )
    }
}
