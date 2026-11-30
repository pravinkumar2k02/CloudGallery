package app.ptgallery.restore

import androidx.room.withTransaction
import app.ptgallery.backup.toEntity
import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.common.io.Hashing
import app.ptgallery.common.io.toHex
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.telegram.RemoteDocument
import app.ptgallery.common.telegram.RemoteNaming
import app.ptgallery.common.telegram.TelegramGateway
import app.ptgallery.crypto.Catalog
import app.ptgallery.crypto.CatalogCodec
import app.ptgallery.crypto.CatalogObject
import app.ptgallery.crypto.CatalogPart
import app.ptgallery.crypto.ContainerHeader
import app.ptgallery.crypto.ContainerReader
import app.ptgallery.crypto.ContainerType
import app.ptgallery.crypto.RecoverySecret
import app.ptgallery.crypto.SealedHeader
import app.ptgallery.crypto.VaultKey
import app.ptgallery.data.db.EncryptedCatalogEntity
import app.ptgallery.data.db.EventType
import app.ptgallery.data.db.ObjectState
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.db.RestoredPersonEntity
import app.ptgallery.data.db.TombstoneEntity
import app.ptgallery.data.security.VaultProvider
import app.ptgallery.data.settings.SettingsStore
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class CatalogCandidate(val document: RemoteDocument, val vaultId: String, val sequence: Long)

data class CatalogRestoreSummary(
    val objects: Int,
    val sequence: Long,
    val createdAtMs: Long,
    /** Newer catalogs that failed verification and were skipped. */
    val corruptedSkipped: Int,
)

data class RecoveryScanSummary(val recovered: Int, val incomplete: Int, val unreadable: Int)

/** Finds, authenticates and imports the encrypted remote index. */
class RemoteCatalogService(
    private val gateway: TelegramGateway,
    private val vaults: VaultProvider,
    private val database: PtgDatabase,
    private val settings: SettingsStore,
    private val workDirectory: File,
    private val io: CoroutineDispatcher,
    private val clock: () -> Long,
) {
    /** Every application document in the chat, newest first. */
    private suspend fun forEachDocument(chatId: Long, maxPages: Int, action: (RemoteDocument) -> Unit) {
        var cursor = 0L
        for (page in 0 until maxPages) {
            currentCoroutineContext().ensureActive()
            val result = gateway.listDocuments(chatId, cursor).getOrThrow()
            result.documents.forEach(action)
            if (result.isLast) return
            cursor = result.nextCursor
        }
    }

    suspend fun findCandidates(chatId: Long, vaultId: String? = null, maxPages: Int = MAX_PAGES): List<CatalogCandidate> {
        val found = ArrayList<CatalogCandidate>()
        forEachDocument(chatId, maxPages) { document ->
            val parsed = RemoteNaming.parse(document.fileName)
            if (parsed is RemoteNaming.Parsed.Catalog && (vaultId == null || parsed.vaultId == vaultId)) {
                found += CatalogCandidate(document, parsed.vaultId, parsed.sequence)
            }
        }
        return found.sortedWith(
            compareByDescending<CatalogCandidate> { it.document.dateSeconds }
                .thenByDescending { it.sequence }
                .thenByDescending { it.document.messageId },
        )
    }

    suspend fun download(candidate: CatalogCandidate): File = withContext(io) {
        workDirectory.mkdirs()
        val file = File(workDirectory, candidate.document.fileName)
        gateway.download(candidate.document, file) {}.getOrThrow()
        file
    }

    private fun vaultFor(header: ContainerHeader, secret: RecoverySecret?, cache: MutableMap<String, VaultKey>): VaultKey {
        val id = header.vaultId.toHex()
        cache[id]?.let { return it }
        val known = vaults.vaultFor(id)
        val vault = when {
            known != null -> known
            // No portable slot means a device-bound backup, which only its own device can open.
            secret == null || header.keySlots.isEmpty() -> throw AppException(AppError.VaultLocked)
            else -> vaults.unlockAndRemember(header.vaultId, header.keySlots, secret)
        }
        cache[id] = vault
        return vault
    }

    /**
     * Restores the index from the newest catalog that verifies, falling back to older ones.
     *
     * @throws AppException VaultLocked (a secret is needed), WrongRecoverySecret,
     *   CatalogNotFound or CatalogCorrupted.
     */
    suspend fun restoreLatest(chatId: Long, secret: RecoverySecret?): CatalogRestoreSummary = withContext(io) {
        val candidates = findCandidates(chatId)
        if (candidates.isEmpty()) throw AppException(AppError.CatalogNotFound)
        val cache = HashMap<String, VaultKey>()
        var corrupted = 0
        var keyProblem: AppException? = null
        val failedVaults = HashSet<String>()
        for (candidate in candidates) {
            if (candidate.vaultId in failedVaults) continue
            currentCoroutineContext().ensureActive()
            val file = download(candidate)
            try {
                val header = file.inputStream().buffered().use { SealedHeader.read(it).header }
                if (header.vaultId.toHex() != candidate.vaultId) throw AppException(AppError.CatalogCorrupted)
                val vault = try {
                    vaultFor(header, secret, cache)
                } catch (e: AppException) {
                    if (e.error != AppError.VaultLocked && e.error != AppError.WrongRecoverySecret) throw e
                    // Perhaps an older backup of another vault opens with this secret.
                    keyProblem = e
                    failedVaults += candidate.vaultId
                    continue
                }
                val catalog = CatalogCodec.open(file, vault).catalog
                // The sequence in the name is untrusted; it must agree with the sealed content.
                if (catalog.sequence != candidate.sequence) throw AppException(AppError.CatalogCorrupted)
                val imported = import(catalog, chatId)
                remember(candidate, catalog, Hashing.sha256Hex(file))
                database.events().insert(
                    app.ptgallery.data.db.BackupEventEntity(atMs = clock(), type = EventType.CATALOG_REBUILT),
                )
                return@withContext CatalogRestoreSummary(imported, catalog.sequence, catalog.createdAtMs, corrupted)
            } catch (e: AppException) {
                when (e.error) {
                    AppError.CatalogCorrupted, AppError.CorruptedData, AppError.MissingChunk -> corrupted++
                    else -> throw e
                }
            } finally {
                file.delete()
            }
        }
        throw keyProblem ?: AppException(AppError.CatalogCorrupted)
    }

    private suspend fun remember(candidate: CatalogCandidate, catalog: Catalog, sha: String) {
        if (database.backup().catalogs(catalog.vaultId).any { it.messageId == candidate.document.messageId }) return
        val document = candidate.document
        database.backup().insertCatalog(
            EncryptedCatalogEntity(
                vaultId = catalog.vaultId, sequence = catalog.sequence, chatId = document.chatId,
                messageId = document.messageId, remoteFileId = document.remoteFileId, uniqueId = document.uniqueId,
                fileName = document.fileName, sizeBytes = document.sizeBytes, ciphertextSha256 = sha,
                objectCount = catalog.objectCount, createdAtMs = catalog.createdAtMs,
            ),
        )
    }

    /** Merges an authenticated catalog into the local index. Local deletions stay deleted. */
    suspend fun import(catalog: Catalog, chatId: Long): Int = database.withTransaction {
        val localTombstones = database.tombstones().all().map { it.objectId }.toHashSet()
        database.tombstones().upsert(catalog.tombstones.map { TombstoneEntity(it.objectId, it.deletedAtMs) })
        val deleted = localTombstones + catalog.tombstones.map { it.objectId }
        catalog.tombstones.forEach { database.backup().deleteObject(it.objectId) }
        var count = 0
        for (entry in catalog.objects) {
            if (entry.objectId in deleted) continue
            if (importObject(entry, catalog.vaultId, chatId)) count++
        }
        database.restoredPeople().clear()
        database.restoredPeople().upsert(
            catalog.people.flatMap { person -> person.objectIds.map { RestoredPersonEntity(person.name, it) } },
        )
        count
    }

    private suspend fun importObject(entry: CatalogObject, vaultId: String, chatId: Long): Boolean {
        val backup = database.backup()
        val existing = backup.getObject(entry.objectId)
        if (existing != null && existing.state != ObjectState.PENDING) return true
        // Link to an identical local file, so it is shown as backed up and not uploaded again.
        val local = database.localMedia().withSize(entry.plaintextSize)
            .firstOrNull { it.contentSha256 == entry.plaintextSha256 }
        val partChat = entry.parts.firstOrNull()?.chatId ?: chatId
        backup.upsertObject(entry.toEntity(vaultId, local?.mediaKey, partChat))
        entry.parts.forEach { backup.upsertPart(it.toEntity(entry.objectId)) }
        if (local != null && local.status == BackupStatus.DISCOVERED && database.queue().get(local.mediaKey) == null) {
            database.localMedia().setBackupState(local.mediaKey, BackupStatus.BACKED_UP, entry.objectId)
        }
        return true
    }

    /**
     * Slow path for a lost or damaged catalog: rebuilds entries from the encrypted metadata in
     * every media part header, downloading only the first bytes of one part per object.
     */
    suspend fun recoveryScan(
        chatId: Long,
        secret: RecoverySecret?,
        onProgress: suspend (Int, Int) -> Unit = { _, _ -> },
    ): RecoveryScanSummary = withContext(io) {
        val parts = LinkedHashMap<String, HashMap<Int, RemoteDocument>>()
        forEachDocument(chatId, MAX_PAGES) { document ->
            val parsed = RemoteNaming.parse(document.fileName)
            if (parsed is RemoteNaming.Parsed.MediaPart) {
                // Newest first: a later re-upload of the same part replaces older attempts.
                parts.getOrPut(parsed.objectId) { HashMap() }.putIfAbsent(parsed.partIndex, document)
            }
        }
        val cache = HashMap<String, VaultKey>()
        var recovered = 0
        var incomplete = 0
        var unreadable = 0
        var wrongSecret: AppException? = null
        var index = 0
        for ((objectId, documents) in parts) {
            currentCoroutineContext().ensureActive()
            onProgress(index++, parts.size)
            val sample = documents.values.first()
            try {
                val prefix = gateway.downloadPrefix(sample, HEADER_PREFIX_BYTES).getOrThrow()
                val sealed = SealedHeader.read(prefix.inputStream())
                val header = sealed.header
                if (header.type != ContainerType.MEDIA_PART || header.objectId.toHex() != objectId) {
                    throw AppException(AppError.CorruptedData)
                }
                val vault = vaultFor(header, secret, cache)
                val described = CatalogObject.decodeFromPart(ContainerReader.openMetadata(sealed, vault))
                if (!described.isStructurallyValid() || described.objectId != objectId ||
                    described.partCount != header.partCount
                ) {
                    throw AppException(AppError.CorruptedData)
                }
                if ((0 until header.partCount).any { it !in documents }) {
                    incomplete++
                    continue
                }
                if (database.tombstones().all().any { it.objectId == objectId }) continue
                val rebuilt = described.copy(
                    parts = (0 until header.partCount).map { partIndex ->
                        val doc = documents.getValue(partIndex)
                        // The ciphertext hash is unknown; authenticated decryption still verifies content.
                        CatalogPart(partIndex, doc.chatId, doc.messageId, doc.remoteFileId, doc.uniqueId, doc.fileName, doc.sizeBytes, "")
                    },
                )
                database.withTransaction { importObject(rebuilt, header.vaultId.toHex(), chatId) }
                recovered++
            } catch (e: AppException) {
                when (e.error) {
                    AppError.VaultLocked, AppError.WrongRecoverySecret -> {
                        wrongSecret = e
                        unreadable++
                    }

                    AppError.CorruptedData, AppError.CatalogCorrupted, AppError.RemoteMessageDeleted,
                    is AppError.UnsupportedFormat,
                    -> unreadable++

                    else -> throw e
                }
            }
        }
        // If nothing opened because of the key, say so rather than reporting an empty backup.
        if (recovered == 0) wrongSecret?.let { throw it }
        if (recovered > 0) settings.update { it.copy(catalogDirty = true) }
        RecoveryScanSummary(recovered, incomplete, unreadable)
    }

    private companion object {
        const val MAX_PAGES = 10_000
        const val HEADER_PREFIX_BYTES = 64 * 1024
    }
}
