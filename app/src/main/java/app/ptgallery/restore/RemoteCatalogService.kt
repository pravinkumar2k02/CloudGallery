package app.ptgallery.restore

import androidx.room.withTransaction
import app.ptgallery.backup.metadata
import app.ptgallery.backup.toEntity
import app.ptgallery.backup.toJson
import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.common.io.toHex
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.model.LocalAvailability
import app.ptgallery.common.model.MediaKind
import app.ptgallery.common.model.RemoteAvailability
import app.ptgallery.common.telegram.RemoteDocument
import app.ptgallery.common.telegram.RemoteNaming
import app.ptgallery.common.telegram.TelegramGateway
import app.ptgallery.crypto.Catalog
import app.ptgallery.crypto.CatalogAlbum
import app.ptgallery.crypto.CatalogObject
import app.ptgallery.crypto.CatalogPart
import app.ptgallery.crypto.ContainerHeader
import app.ptgallery.crypto.ContainerReader
import app.ptgallery.crypto.ContainerType
import app.ptgallery.crypto.PtgPrefix
import app.ptgallery.crypto.RecoverySecret
import app.ptgallery.crypto.SealedHeader
import app.ptgallery.crypto.VaultKey
import app.ptgallery.data.db.BackupAlbumEntity
import app.ptgallery.data.db.BackupAlbumMediaCrossRef
import app.ptgallery.data.db.EncryptedCatalogEntity
import app.ptgallery.data.db.ObjectState
import app.ptgallery.data.db.PartState
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.db.RestoredPersonEntity
import app.ptgallery.data.db.TombstoneEntity
import app.ptgallery.data.security.VaultProvider
import app.ptgallery.data.settings.SettingsStore
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class CatalogCandidate(val document: RemoteDocument, val vaultId: String, val sequence: Long)

/** What one catalog added to this device's index. */
data class ImportResult(val listed: Int, val added: List<String>)

/** The authenticated description stored at the start of every uploaded part. */
class PartDescription(val header: ContainerHeader, val backup: CatalogObject)

/** A backup read from the start of one of its parts. */
sealed interface RebuiltObject {
    /** Every part is in the chat: [entry] is the index entry with those parts filled in. */
    class Complete(val header: ContainerHeader, val entry: CatalogObject, val described: CatalogObject) : RebuiltObject

    /** Some parts are not (yet) in the chat: [present] of [needed] are there. */
    class Incomplete(val header: ContainerHeader, val present: Int, val needed: Int) : RebuiltObject
}

/** Keys opened during one run, so that each passphrase derivation happens once. */
class VaultCache : AutoCloseable {
    private val keys = HashMap<String, VaultKey>()

    operator fun get(id: String): VaultKey? = keys[id]
    operator fun set(id: String, key: VaultKey) {
        keys[id] = key
    }

    override fun close() {
        keys.values.forEach { it.close() }
        keys.clear()
    }
}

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
    /** The index files among [documents], newest first. */
    fun candidatesIn(documents: Collection<RemoteDocument>, vaultId: String? = null): List<CatalogCandidate> =
        documents.mapNotNull { document ->
            val parsed = RemoteNaming.parse(document.fileName)
            if (parsed is RemoteNaming.Parsed.Catalog && (vaultId == null || parsed.vaultId == vaultId)) {
                CatalogCandidate(document, parsed.vaultId, parsed.sequence)
            } else {
                null
            }
        }.sortedWith(
            compareByDescending<CatalogCandidate> { it.document.dateSeconds }
                .thenByDescending { it.sequence }
                .thenByDescending { it.document.messageId },
        )

    suspend fun findCandidates(chatId: Long, vaultId: String? = null, maxPages: Int = MAX_PAGES): List<CatalogCandidate> {
        val found = ArrayList<RemoteDocument>()
        var cursor = 0L
        for (page in 0 until maxPages) {
            currentCoroutineContext().ensureActive()
            val result = gateway.listDocuments(chatId, cursor).getOrThrow()
            found += result.documents
            if (result.isLast) break
            cursor = result.nextCursor
        }
        return candidatesIn(found, vaultId)
    }

    /**
     * One index file at a time: "Load from Telegram" and a recovery scan can run together,
     * and neither may remove a file the other is reading.
     */
    private val downloads = Mutex()

    /** Downloads one index for [use] and deletes it afterwards, also when cancelled. */
    suspend fun <T> withDownload(candidate: CatalogCandidate, use: suspend (File) -> T): T = downloads.withLock {
        val file = download(candidate)
        try {
            use(file)
        } finally {
            file.delete()
        }
    }

    private suspend fun download(candidate: CatalogCandidate): File = withContext(io) {
        workDirectory.mkdirs()
        val file = File(workDirectory, candidate.document.fileName)
        var complete = false
        try {
            gateway.download(candidate.document, file) {}.getOrThrow()
            complete = true
        } finally {
            // A cancelled or failed download leaves nothing behind.
            if (!complete) file.delete()
        }
        file
    }

    /** Removes index downloads left by a killed process. */
    suspend fun deleteLeftovers() {
        downloads.withLock { workDirectory.listFiles().orEmpty().forEach { it.delete() } }
    }

    /**
     * The key for a container, from this device or by unlocking one of its slots.
     *
     * @throws AppException VaultLocked (a secret is needed) or WrongRecoverySecret.
     */
    fun vaultFor(header: ContainerHeader, secret: RecoverySecret?, cache: VaultCache): VaultKey = synchronized(cache) {
        val id = header.vaultId.toHex()
        cache[id]?.let { return@synchronized it }
        val known = vaults.vaultFor(id)
        val vault = when {
            known != null -> known
            // No portable slot means a device-bound backup, which only its own device can open.
            secret == null || header.keySlots.isEmpty() -> throw AppException(AppError.VaultLocked)
            else -> vaults.unlockAndRemember(header.vaultId, header.keySlots, secret)
        }
        cache[id] = vault
        vault
    }

    /** Reads and authenticates the start of an uploaded part, downloading only those bytes. */
    suspend fun describePart(
        document: RemoteDocument,
        beforeDecrypting: suspend () -> Unit = {},
        vaultOf: (ContainerHeader) -> VaultKey,
    ): PartDescription {
        var prefix = gateway.downloadPrefix(document, HEADER_PREFIX_BYTES).getOrThrow()
        val required = PtgPrefix.requiredLength(prefix) ?: throw AppException(AppError.CorruptedData)
        if (required > prefix.size) prefix = gateway.downloadPrefix(document, required).getOrThrow()
        beforeDecrypting()
        val sealed = SealedHeader.read(prefix.inputStream())
        if (sealed.header.type != ContainerType.MEDIA_PART) throw AppException(AppError.CorruptedData)
        val metadata = ContainerReader.openMetadata(sealed, vaultOf(sealed.header))
        val described = CatalogObject.decodeFromPart(metadata)
        if (!described.isStructurallyValid() || described.objectId != sealed.header.objectId.toHex() ||
            described.partCount != sealed.header.partCount
        ) {
            throw AppException(AppError.CorruptedData)
        }
        return PartDescription(sealed.header, described)
    }

    /**
     * Rebuilds the index entry of [objectId] from the parts of it found in the chat, reading only the
     * start of one part. The ciphertext hash of a part is unknown this way; authenticated decryption
     * still checks the content when it is opened.
     *
     * @throws AppException CorruptedData and the like for a part that is not what its name says,
     * VaultLocked or WrongRecoverySecret when [vaultOf] cannot open it.
     */
    suspend fun rebuildFromParts(
        objectId: String,
        documents: Map<Int, RemoteDocument>,
        vaultOf: (ContainerHeader) -> VaultKey,
    ): RebuiltObject {
        val sample = documents[0] ?: documents.values.first()
        val description = describePart(sample, vaultOf = vaultOf)
        val header = description.header
        if (header.objectId.toHex() != objectId) throw AppException(AppError.CorruptedData)
        if ((0 until header.partCount).any { it !in documents }) {
            return RebuiltObject.Incomplete(header, documents.keys.count { it in 0 until header.partCount }, header.partCount)
        }
        val entry = description.backup.copy(
            preview = null,
            parts = (0 until header.partCount).map { index ->
                val document = documents.getValue(index)
                CatalogPart(
                    index, document.chatId, document.messageId, document.remoteFileId, document.uniqueId,
                    document.fileName, document.sizeBytes, "",
                )
            },
        )
        return RebuiltObject.Complete(header, entry, description.backup)
    }

    /** Records a verified index so it can be used as the base of the next one. */
    suspend fun remember(candidate: CatalogCandidate, catalog: Catalog, sha256: String) {
        if (database.backup().catalogs(catalog.vaultId).any { it.messageId == candidate.document.messageId }) return
        val document = candidate.document
        database.backup().insertCatalog(
            EncryptedCatalogEntity(
                vaultId = catalog.vaultId, sequence = catalog.sequence, chatId = document.chatId,
                messageId = document.messageId, remoteFileId = document.remoteFileId, uniqueId = document.uniqueId,
                fileName = document.fileName, sizeBytes = document.sizeBytes, ciphertextSha256 = sha256,
                objectCount = catalog.objectCount, createdAtMs = catalog.createdAtMs,
            ),
        )
    }

    /**
     * Merges an authenticated index into the local one in a single transaction. Deletions
     * recorded as tombstones stay deleted. Nothing is removed just because an index doesn't
     * list it.
     */
    suspend fun import(catalog: Catalog, chatId: Long): ImportResult = database.withTransaction {
        val localTombstones = database.tombstones().all().map { it.objectId }.toHashSet()
        database.tombstones().upsert(catalog.tombstones.map { TombstoneEntity(it.objectId, it.deletedAtMs) })
        val deleted = localTombstones + catalog.tombstones.map { it.objectId }
        catalog.tombstones.forEach { forget(it.objectId) }
        val added = ArrayList<String>()
        val present = ArrayList<CatalogObject>()
        for (entry in catalog.objects) {
            if (entry.objectId in deleted) continue
            if (importObject(entry, catalog.vaultId, chatId)) added += entry.objectId
            present += entry
        }
        importAlbums(catalog, present)
        // Face grouping covers still photos only, so backups of anything else get no names.
        val photos = present.filter { it.kind == MediaKind.PHOTO }.mapTo(HashSet()) { it.objectId }
        present.map { it.objectId }.chunked(500).forEach { database.restoredPeople().deleteFor(it) }
        database.restoredPeople().upsert(
            catalog.people.flatMap { person ->
                person.objectIds.filter { it in photos }.map { RestoredPersonEntity(person.name, it) }
            },
        )
        ImportResult(present.size, added)
    }

    /** Adds one backup rebuilt from its own part headers. Returns true if it was new. */
    suspend fun importDiscovered(entry: CatalogObject, vaultId: String, chatId: Long): Boolean =
        database.withTransaction {
            if (database.tombstones().count(entry.objectId) > 0) return@withTransaction false
            val added = importObject(entry, vaultId, chatId)
            if (added) importAlbums(null, listOf(entry))
            added
        }

    /** A backup deleted elsewhere: its record goes, and local copies say it was removed. */
    private suspend fun forget(objectId: String) {
        val backup = database.backup()
        if (backup.getObject(objectId) == null) return
        for (item in database.localMedia().linkedTo(objectId)) {
            database.queue().delete(item.mediaKey)
            if (item.availability == LocalAvailability.DELETED) {
                database.localMedia().delete(listOf(item.mediaKey))
            } else {
                database.localMedia().setBackupState(item.mediaKey, BackupStatus.REMOTE_DELETED, null)
            }
        }
        database.restore().delete(objectId)
        database.previews().delete(objectId)
        backup.deleteObject(objectId)
    }

    /** @return true if the object wasn't in the index before. */
    private suspend fun importObject(entry: CatalogObject, vaultId: String, chatId: Long): Boolean {
        val backup = database.backup()
        val existing = backup.getObject(entry.objectId)
        if (existing != null && existing.state == ObjectState.DELETE_PENDING) return false
        if (existing != null && existing.state == ObjectState.COMPLETE) {
            update(existing.objectId, entry)
            return false
        }
        // Link to an identical local file, so it is shown as backed up and not uploaded again.
        val local = database.localMedia().withSize(entry.plaintextSize)
            .firstOrNull { it.contentSha256 == entry.plaintextSha256 }
        val partChat = entry.parts.firstOrNull()?.chatId ?: chatId
        // Whether Telegram still has every part is confirmed by reconciliation.
        backup.upsertObject(entry.toEntity(vaultId, local?.mediaKey, partChat))
        entry.parts.forEach { backup.upsertPart(it.toEntity(entry.objectId)) }
        if (local != null && local.status == BackupStatus.DISCOVERED && database.queue().get(local.mediaKey) == null) {
            database.localMedia().setBackupState(local.mediaKey, BackupStatus.BACKED_UP, entry.objectId)
        }
        return existing == null
    }

    /** Refreshes what an index knows about a backup that is already here. */
    private suspend fun update(objectId: String, entry: CatalogObject) {
        val backup = database.backup()
        val stored = backup.parts(objectId).associateBy { it.partIndex }
        var moved = false
        for (part in entry.parts) {
            val current = stored[part.index]
            if (current == null || current.chatId != part.chatId || current.messageId != part.messageId) {
                // A different message: whether it's really there is checked by reconciliation.
                if (current == null || current.state == PartState.MISSING) {
                    backup.upsertPart(part.toEntity(objectId))
                    moved = true
                }
            } else if (part.remoteFileId.isNotEmpty() && current.remoteFileId != part.remoteFileId) {
                backup.upsertPart(current.copy(remoteFileId = part.remoteFileId, uniqueId = part.uniqueId))
            }
        }
        val entity = backup.getObject(objectId) ?: return
        if (moved && !entity.remoteAvailability.isUsable) {
            backup.setRemoteAvailability(objectId, RemoteAvailability.UNKNOWN, 0)
        }
        // This phone's own file is the better source of names while it is still here.
        val hasLocalCopy = database.localMedia().linkedTo(objectId).any { it.availability == LocalAvailability.AVAILABLE }
        if (!hasLocalCopy && entity.metadata() != entry.metadata) backup.setMetadata(objectId, entry.metadata.toJson())
    }

    /**
     * Membership comes from the index's album list. Indexes made before albums had ids carry
     * only names, from which the same stable ids are derived every time.
     */
    private suspend fun importAlbums(catalog: Catalog?, present: List<CatalogObject>) {
        val ids = present.mapTo(HashSet()) { it.objectId }
        val listed = catalog?.albums.orEmpty().filter { CatalogAlbum.isValidId(it.id) }
        val albums = listed.ifEmpty { derivedAlbums(present) }
        val dao = database.backupAlbums()
        val wanted = HashMap<String, HashSet<String>>()
        for (album in albums) {
            val members = album.objectIds.filter { it in ids }
            if (members.isEmpty()) continue
            val existing = dao.get(album.id)
            when {
                existing == null -> dao.upsert(
                    BackupAlbumEntity(
                        album.id, album.name, album.relativePath, null,
                        album.createdAtMs.takeIf { it > 0 } ?: clock(), album.updatedAtMs,
                    ),
                )

                existing.originalLocalBucketId == null && album.updatedAtMs > existing.updatedAtMs -> dao.upsert(
                    existing.copy(displayName = album.name, relativePath = album.relativePath, updatedAtMs = album.updatedAtMs),
                )
            }
            dao.link(members.map { BackupAlbumMediaCrossRef(album.id, it) })
            members.forEach { wanted.getOrPut(it) { HashSet() } += album.id }
        }
        // An item moved between albums on another device leaves the old one here too. Albums fed
        // by this phone's own folders are managed by this phone.
        if (listed.isEmpty()) return
        for ((objectId, keep) in wanted) {
            dao.membershipsOf(objectId)
                .filter { it.backupAlbumId !in keep && dao.get(it.backupAlbumId)?.originalLocalBucketId == null }
                .forEach { dao.unlink(it.backupAlbumId, listOf(objectId)) }
        }
    }

    private fun derivedAlbums(objects: List<CatalogObject>): List<CatalogAlbum> =
        objects.mapNotNull { entry ->
            val metadata = entry.metadata
            val name = metadata.albumName.ifBlank { metadata.relativePath.trimEnd('/').substringAfterLast('/') }
            if (name.isBlank()) return@mapNotNull null
            val id = metadata.albumId.takeIf(CatalogAlbum::isValidId)
                ?: CatalogAlbum.legacyId(metadata.relativePath, metadata.albumName)
            Triple(id, name to metadata.relativePath, entry)
        }.groupBy { it.first }.map { (id, members) ->
            val (name, path) = members.first().second
            CatalogAlbum(
                id, name, path, members.minOf { it.third.createdAtMs }, 0,
                members.map { it.third.objectId },
            )
        }

    suspend fun markCatalogDirty() = settings.update { it.copy(catalogDirty = true) }

    private companion object {
        const val MAX_PAGES = 10_000
        const val HEADER_PREFIX_BYTES = 64 * 1024
    }
}
