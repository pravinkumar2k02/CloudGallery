package app.ptgallery.backup

import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.common.error.Outcome
import app.ptgallery.common.io.Hashing
import app.ptgallery.common.io.toHex
import app.ptgallery.common.model.MediaKind
import app.ptgallery.common.telegram.RemoteNaming
import app.ptgallery.common.telegram.TelegramGateway
import app.ptgallery.common.telegram.UploadRequest
import app.ptgallery.crypto.Catalog
import app.ptgallery.crypto.CatalogAlbum
import app.ptgallery.crypto.CatalogCodec
import app.ptgallery.crypto.CatalogPerson
import app.ptgallery.crypto.RandomSource
import app.ptgallery.crypto.SecureRandomSource
import app.ptgallery.crypto.Tombstone
import app.ptgallery.data.db.EncryptedCatalogEntity
import app.ptgallery.data.db.EventType
import app.ptgallery.data.db.PartState
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.security.ActiveVault
import app.ptgallery.data.settings.SettingsStore
import app.ptgallery.restore.RemoteCatalogService
import java.io.File
import java.io.IOException
import kotlinx.coroutines.flow.flowOf

/** Keeps an encrypted, versioned snapshot of the backup index in the destination chat. */
class CatalogSync(
    private val database: PtgDatabase,
    private val repository: BackupRepository,
    private val gateway: TelegramGateway,
    private val supervisor: UploadSupervisor,
    private val remote: RemoteCatalogService,
    private val settings: SettingsStore,
    private val outgoingDirectory: File,
    private val clock: () -> Long,
    private val random: RandomSource = SecureRandomSource,
) {
    /** @return null if nothing needed doing. */
    suspend fun sync(chatId: Long, vault: ActiveVault, userInitiated: Boolean): SupervisedResult? {
        if (!settings.current().catalogDirty) return null
        // Cleared before the snapshot: a change made during the upload marks it dirty again.
        settings.update { it.copy(catalogDirty = false) }
        var succeeded = false
        try {
            val result = publish(chatId, vault, userInitiated)
            succeeded = result is SupervisedResult.Uploaded
            return result
        } catch (e: AppException) {
            return SupervisedResult.Failed(e.error)
        } catch (_: IOException) {
            return SupervisedResult.Failed(AppError.EncryptionFailed)
        } finally {
            if (!succeeded) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    settings.update { it.copy(catalogDirty = true) }
                }
            }
        }
    }

    private suspend fun publish(chatId: Long, vault: ActiveVault, userInitiated: Boolean): SupervisedResult {
        val vaultId = vault.key.id.toHex()
        val latestLocal = database.backup().catalogs(vaultId).firstOrNull()
        var baseSequence = latestLocal?.sequence ?: 0
        var previousSha = latestLocal?.ciphertextSha256

        // Another device sharing this vault may have published since we last did; merge, don't clobber.
        val newest = remote.findCandidates(chatId, vaultId, RECENT_PAGES).maxByOrNull { it.sequence }
        if (newest != null && newest.sequence > baseSequence) {
            remote.withDownload(newest) { file ->
                try {
                    remote.import(CatalogCodec.open(file, vault.key).catalog, chatId)
                    previousSha = Hashing.sha256Hex(file)
                } catch (e: AppException) {
                    // A damaged remote catalog is superseded by the one about to be written.
                    if (e.error != AppError.CatalogCorrupted) throw e
                }
            }
            baseSequence = newest.sequence
        }

        val catalog = build(vaultId, baseSequence + 1, previousSha)
        outgoingDirectory.mkdirs()
        val name = RemoteNaming.catalogFileName(vaultId, catalog.sequence, random.nextBytes(8).toHex())
        val file = File(outgoingDirectory, name)
        try {
            val written = file.outputStream().use { CatalogCodec.seal(catalog, vault.key, vault.slots, it) }
            val result = supervisor.upload(
                UploadRequest(chatId, file, RemoteNaming.CATALOG_CAPTION), file.length(), userInitiated, flowOf(true),
            )
            if (result !is SupervisedResult.Uploaded) return result
            val document = result.document
            when (val stored = gateway.getDocument(document.chatId, document.messageId)) {
                is Outcome.Failure -> return SupervisedResult.Failed(stored.error)
                is Outcome.Success -> if (stored.value?.sizeBytes != written.ciphertextSize) {
                    return SupervisedResult.Failed(AppError.UploadInterrupted)
                }
            }
            database.backup().insertCatalog(
                EncryptedCatalogEntity(
                    vaultId = vaultId, sequence = catalog.sequence, chatId = document.chatId,
                    messageId = document.messageId, remoteFileId = document.remoteFileId,
                    uniqueId = document.uniqueId, fileName = name, sizeBytes = written.ciphertextSize,
                    ciphertextSha256 = written.ciphertextSha256, objectCount = catalog.objectCount,
                    createdAtMs = catalog.createdAtMs,
                ),
            )
            repository.record(EventType.CATALOG_UPLOADED, bytes = written.ciphertextSize)
            prune(vaultId)
            return result
        } finally {
            file.delete()
        }
    }

    /** Keeps a few older generations as a fallback and removes the rest. */
    private suspend fun prune(vaultId: String) {
        val old = database.backup().catalogs(vaultId).drop(GENERATIONS_KEPT)
        for ((chat, entries) in old.groupBy { it.chatId }) {
            if (gateway.delete(chat, entries.map { it.messageId }) is Outcome.Success) {
                entries.forEach { database.backup().deleteCatalog(it.id) }
            }
        }
    }

    suspend fun build(vaultId: String, sequence: Long, previousSha: String?): Catalog {
        val backup = database.backup()
        val mediaByKey = database.localMedia().snapshot().associateBy { it.mediaKey }
        // A backup Telegram has lost or damaged is left out; its record stays on this device.
        val listed = backup.completeObjects().filter { it.vaultId == vaultId && it.remoteAvailability.isUsable }
        val objects = listed.mapNotNull { entity ->
            val parts = backup.parts(entity.objectId).filter { it.state == PartState.CONFIRMED }
            if (parts.size != entity.partCount) return@mapNotNull null
            val stored = entity.metadata()
            // Reflect later renames, moves and favourites while the content is still the same.
            val local = entity.mediaKey?.let(mediaByKey::get)?.takeIf { it.contentSha256 == entity.plaintextSha256 }
            val metadata = if (local == null) {
                stored
            } else {
                stored.copy(
                    displayName = local.displayName, relativePath = local.relativePath,
                    albumName = local.bucketName, favorite = local.favorite,
                )
            }
            entity.toCatalogObject(parts, metadata)
        }
        val photos = objects.filter { it.kind == MediaKind.PHOTO }.mapTo(HashSet()) { it.objectId }
        return Catalog(
            vaultId = vaultId,
            sequence = sequence,
            createdAtMs = clock(),
            previousSha256 = previousSha,
            objects = objects,
            tombstones = database.tombstones().all().map { Tombstone(it.objectId, it.deletedAtMs) },
            people = if (settings.current().includePeopleInCatalog) {
                people(mediaByKey.values.associate { it.mediaKey to it.backupObjectId }, photos)
            } else {
                emptyList()
            },
            albums = albums(objects.mapTo(HashSet()) { it.objectId }),
        )
    }

    private suspend fun albums(included: Set<String>): List<CatalogAlbum> {
        val members = database.backupAlbums().memberships().groupBy({ it.backupAlbumId }, { it.backupObjectId })
        return database.backupAlbums().all().mapNotNull { album ->
            val ids = members[album.backupAlbumId].orEmpty().filter { it in included }.sorted()
            if (ids.isEmpty()) {
                null
            } else {
                CatalogAlbum(
                    album.backupAlbumId, album.displayName, album.relativePath, album.createdAtMs, album.updatedAtMs, ids,
                )
            }
        }.sortedBy { it.id }
    }

    /** Names and membership only; face images and embeddings never leave the device. */
    private suspend fun people(objectByMedia: Map<String, String?>, included: Set<String>): List<CatalogPerson> {
        val members = LinkedHashMap<String, LinkedHashSet<String>>()
        database.restoredPeople().all().forEach { members.getOrPut(it.name) { LinkedHashSet() } += it.objectId }
        val refs = database.faces().refs().groupBy { it.personId }
        for (person in database.faces().people()) {
            val name = person.name?.takeIf { it.isNotBlank() } ?: continue
            if (person.hidden) continue
            val ids = refs[person.personId].orEmpty().mapNotNull { objectByMedia[it.mediaKey] }
            members.getOrPut(name) { LinkedHashSet() } += ids
        }
        return members.mapNotNull { (name, ids) ->
            val present = ids.filter { it in included }
            if (present.isEmpty()) null else CatalogPerson(name, present)
        }
    }

    private companion object {
        const val GENERATIONS_KEPT = 3
        const val RECENT_PAGES = 20
    }
}
