package app.ptgallery.testing

import android.content.Context
import androidx.room.Room
import app.ptgallery.backup.BackupEngine
import app.ptgallery.backup.BackupMaintenance
import app.ptgallery.backup.BackupRepository
import app.ptgallery.backup.CatalogSync
import app.ptgallery.backup.EngineConfig
import app.ptgallery.backup.RunResult
import app.ptgallery.backup.UploadSupervisor
import app.ptgallery.common.backup.RetryPolicy
import app.ptgallery.crypto.Argon2Settings
import app.ptgallery.crypto.KdfLimits
import app.ptgallery.crypto.KeySlots
import app.ptgallery.crypto.PtgFormat
import app.ptgallery.crypto.RecoveryKey
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.media.MediaScanner
import app.ptgallery.data.security.SecretStore
import app.ptgallery.data.security.VaultRepository
import app.ptgallery.data.settings.AppSettings
import app.ptgallery.data.telegram.FakeTelegramGateway
import app.ptgallery.restore.RemoteCatalogService
import app.ptgallery.restore.RestoreEngine
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

const val CHUNK = PtgFormat.MIN_CHUNK_BYTES

/** Four chunks per part, so a modest "video" spans several uploads. */
const val PART = 4L * CHUNK

const val PASSPHRASE = "lantern orbit pickle monsoon"

fun content(size: Int, seed: Int) = Random(seed).nextBytes(size)

/**
 * One installation of the app: real database, engine, crypto and restore code. Only the
 * platform edges (media, network, keystore, Telegram, export) are fakes. Two harnesses may
 * share a [telegram] to model restoring on another device.
 */
class Harness(
    context: Context,
    val root: File,
    existingTelegram: FakeTelegramGateway? = null,
    createVault: Boolean = true,
    val media: FakeMediaSource = FakeMediaSource(),
) : AutoCloseable {
    val now = AtomicLong(1_800_000_000_000)
    private val clock: () -> Long = { now.get() }
    private val directory = File(root, UUID.randomUUID().toString())

    val database: PtgDatabase =
        Room.inMemoryDatabaseBuilder(context, PtgDatabase::class.java).allowMainThreadQueries().build()
    val settings = InMemorySettings(AppSettings(cloudBackupEnabled = createVault))
    val network = FakeNetwork()
    val conditions = FakeConditions()
    val telegram = existingTelegram ?: FakeTelegramGateway(File(root, "telegram"), startAuthorized = true, clock = clock)
    val secrets = SecretStore(File(directory, "secrets"), SoftwareDeviceCipher())
    val vaults = VaultRepository(secrets, File(directory, "vault.json"), KeySlots(FastKdf))
    val recoveryKey = RecoveryKey.generate()

    val outgoing = File(directory, "outgoing")
    val restoreDirectory = File(directory, "restore")
    var freeSpace = Long.MAX_VALUE

    val repository = BackupRepository(database, settings, clock)
    val scanner = MediaScanner(media, database, settings, clock)
    val supervisor = UploadSupervisor(telegram, network, conditions, settings, clock, recheckIntervalMs = 25)
    val catalogs = RemoteCatalogService(
        telegram, vaults, database, settings, File(directory, "catalog"), Dispatchers.IO, clock,
    )
    val catalogSync = CatalogSync(database, repository, telegram, supervisor, catalogs, settings, outgoing, clock)
    val maintenance = BackupMaintenance(database, repository, telegram, settings, outgoing, clock)
    val exporter = FakeExporter(File(directory, "exported"))
    val stripper = FakeStripper()
    val restore = RestoreEngine(
        database, repository, telegram, vaults, network, media, exporter, stripper, settings, restoreDirectory,
        Dispatchers.IO, clock, usableSpace = { freeSpace },
    )

    /** A fresh engine, as after the process was killed and restarted. */
    fun newEngine(preferredPartBytes: Long = PART) = BackupEngine(
        database, repository, telegram, vaults, media, network, supervisor, catalogSync, settings, outgoing,
        Dispatchers.IO, clock,
        retryPolicy = RetryPolicy(baseDelayMs = 1_000, maxAttempts = 4, random = Random(5)),
        config = EngineConfig(
            chunkSize = CHUNK, preferredPartBytes = preferredPartBytes, authTimeoutMs = 2_000, storageHeadroomBytes = 0,
        ),
        usableSpace = { freeSpace },
    )

    val engine = newEngine()

    init {
        if (createVault) {
            vaults.setRecoverySecrets(
                PASSPHRASE, recoveryKey, Argon2Settings(KdfLimits.MIN_MEMORY_KIB, KdfLimits.MIN_ITERATIONS),
            )
        }
        runBlocking { telegram.start() }
    }

    suspend fun scanAndQueue(): Int {
        scanner.scan()
        return repository.enqueueEligible()
    }

    suspend fun backUpEverything(): RunResult {
        scanAndQueue()
        return engine.run()
    }

    suspend fun status(key: String) = database.localMedia().get(key)!!.status

    suspend fun objectFor(key: String) = database.localMedia().get(key)!!.backupObjectId?.let {
        database.backup().getObject(it)
    }

    fun mediaDocuments() = telegram.allDocuments().filter { it.fileName.startsWith("ptg_") }
    fun catalogDocuments() = telegram.allDocuments().filter { it.fileName.startsWith("ptgc_") }

    suspend fun chatId() = settings.current().destinationChatId.takeIf { it != 0L } ?: FakeTelegramGateway.USER_ID

    /** Every file below the restore directory: used to prove no plaintext is left behind. */
    fun restoreFiles(): List<String> = restoreDirectory.walkTopDown().filter { it.isFile }.map { it.name }.toList()

    override fun close() = database.close()
}
