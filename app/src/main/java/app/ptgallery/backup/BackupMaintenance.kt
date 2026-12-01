package app.ptgallery.backup

import androidx.room.withTransaction
import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.common.error.Outcome
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.model.LocalAvailability
import app.ptgallery.common.model.RemoteAvailability
import app.ptgallery.common.telegram.RemoteNaming
import app.ptgallery.common.telegram.TelegramGateway
import app.ptgallery.data.db.BackupObjectEntity
import app.ptgallery.data.db.EventType
import app.ptgallery.data.db.ObjectState
import app.ptgallery.data.db.PartState
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.db.TombstoneEntity
import app.ptgallery.data.network.NetworkLeases
import app.ptgallery.data.settings.SettingsStore
import app.ptgallery.preview.ThumbnailStore
import java.io.File

/** Deleting backups, cleaning up leftovers and spot-checking what Telegram still holds. */
class BackupMaintenance(
    private val database: PtgDatabase,
    private val repository: BackupRepository,
    private val gateway: TelegramGateway,
    private val settings: SettingsStore,
    private val outgoingDirectory: File,
    private val clock: () -> Long,
    private val thumbnails: ThumbnailStore,
    private val leases: NetworkLeases,
) {
    /**
     * Deletes the Telegram copies (all versions) behind the given objects. Device originals
     * are never touched. Affected items are marked REMOTE_DELETED; automatic backup uploads
     * the ones still on this phone again at its next run, unless they're excluded.
     */
    suspend fun deleteFromBackup(objectIds: Collection<String>): Outcome<Int> =
        leases.hold(allowOnce = true) { deleteVersions(objectIds) }

    private suspend fun deleteVersions(objectIds: Collection<String>): Outcome<Int> {
        val doomed = LinkedHashMap<String, BackupObjectEntity>()
        val pending = ArrayDeque(objectIds)
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            if (id in doomed) continue
            val entity = database.backup().getObject(id) ?: continue
            doomed[id] = entity
            entity.previousObjectId?.let(pending::add)
            entity.mediaKey?.let { key -> database.backup().objectsForMedia(key).forEach { pending.add(it.objectId) } }
        }
        if (doomed.isEmpty()) return Outcome.Success(0)

        val parts = doomed.keys.flatMap { database.backup().parts(it) }.filter { it.messageId != 0L }
        for ((chatId, inChat) in parts.groupBy { it.chatId }) {
            val result = gateway.delete(chatId, inChat.map { it.messageId })
            if (result is Outcome.Failure) return result
        }

        val now = clock()
        database.withTransaction {
            database.tombstones().upsert(doomed.keys.map { TombstoneEntity(it, now) })
            forgetLocked(doomed.keys, BackupStatus.REMOTE_DELETED)
        }
        doomed.keys.forEach(thumbnails::delete)
        settings.update { it.copy(catalogDirty = true) }
        doomed.keys.forEach { repository.record(EventType.BACKUP_DELETED, it) }
        return Outcome.Success(doomed.size)
    }

    /**
     * Removes one entry that can't be recovered from either side, only after the user confirms.
     * Just its own leftover messages are deleted; other versions and albums are untouched. An
     * entry Telegram can still provide is refused.
     */
    suspend fun removeStaleEntry(objectId: String): Outcome<Unit> =
        leases.hold(allowOnce = true) { removeEntry(objectId) }

    private suspend fun removeEntry(objectId: String): Outcome<Unit> {
        val entity = database.backup().getObject(objectId) ?: return Outcome.Success(Unit)
        if (entity.remoteAvailability.isUsable) return Outcome.Failure(AppError.Unexpected("entry_usable"))
        val parts = database.backup().parts(objectId).filter { it.messageId != 0L && it.state != PartState.MISSING }
        for ((chatId, inChat) in parts.groupBy { it.chatId }) {
            val result = gateway.delete(chatId, inChat.map { it.messageId })
            if (result is Outcome.Failure) return result
        }
        database.withTransaction {
            database.tombstones().upsert(listOf(TombstoneEntity(objectId, clock())))
            forgetLocked(setOf(objectId), BackupStatus.DISCOVERED)
        }
        thumbnails.delete(objectId)
        settings.update { it.copy(catalogDirty = true) }
        repository.record(EventType.STALE_ENTRY_REMOVED, objectId)
        return Outcome.Success(Unit)
    }

    /** Drops database records of backups that were just removed. Runs inside a transaction. */
    private suspend fun forgetLocked(objectIds: Set<String>, localStatus: BackupStatus) {
        val media = database.localMedia()
        for (item in media.snapshot().filter { it.backupObjectId in objectIds }) {
            database.queue().delete(item.mediaKey)
            if (item.availability == LocalAvailability.DELETED) {
                // The row only remembered the backup of a file that's gone.
                media.delete(listOf(item.mediaKey))
            } else {
                media.setBackupState(item.mediaKey, localStatus, null)
            }
        }
        objectIds.forEach {
            database.restore().delete(it)
            database.previews().delete(it)
            database.backup().deleteObject(it)
        }
    }

    /**
     * Removes every message this app created in the destination chats, including catalogs.
     * Irreversible: afterwards nothing can be restored.
     */
    suspend fun deleteAllRemoteBackups(onProgress: suspend (Int) -> Unit = {}): Outcome<Int> =
        leases.hold(allowOnce = true) { deleteEverything(onProgress) }

    private suspend fun deleteEverything(onProgress: suspend (Int) -> Unit): Outcome<Int> {
        // Otherwise automatic backup would upload everything on this phone again. Done first, so
        // it holds even if the deletion stops halfway.
        settings.update { it.copy(autoBackupNewMedia = false) }
        val chats = LinkedHashSet<Long>()
        settings.current().destinationChatId.takeIf { it != 0L }?.let(chats::add)
        database.backup().allParts().forEach { chats += it.chatId }
        if (chats.isEmpty()) {
            when (val saved = gateway.savedMessages()) {
                is Outcome.Success -> chats += saved.value.chatId
                is Outcome.Failure -> return saved
            }
        }
        var deleted = 0
        for (chatId in chats) {
            val mine = ArrayList<Long>()
            var cursor = 0L
            do {
                val page = when (val result = gateway.listDocuments(chatId, cursor)) {
                    is Outcome.Success -> result.value
                    is Outcome.Failure -> return result
                }
                // Only files named by this app are touched; anything else in the chat stays.
                mine += page.documents.filter { RemoteNaming.parse(it.fileName) != null }.map { it.messageId }
                cursor = page.nextCursor
            } while (!page.isLast)
            for (batch in mine.chunked(100)) {
                val result = gateway.delete(chatId, batch)
                if (result is Outcome.Failure) return result
                deleted += batch.size
                onProgress(deleted)
            }
        }
        database.withTransaction {
            val backup = database.backup()
            backup.allObjects().forEach {
                database.restore().delete(it.objectId)
                backup.deleteObject(it.objectId)
            }
            backup.clearCatalogs()
            database.backupAlbums().clear()
            database.previews().clear()
            database.remoteTasks().clear()
            database.remoteTasks().deleteOrphanedInventory()
            database.remoteTasks().deleteOrphanedResults()
            database.restoredPeople().clear()
            database.queue().clear()
            database.localMedia().snapshot().forEach {
                if (it.availability == LocalAvailability.DELETED) {
                    database.localMedia().delete(listOf(it.mediaKey))
                } else if (it.status != BackupStatus.DISCOVERED) {
                    val next = if (it.backupObjectId != null) BackupStatus.REMOTE_DELETED else BackupStatus.DISCOVERED
                    database.localMedia().setBackupState(it.mediaKey, next, null)
                }
            }
        }
        thumbnails.clear()
        settings.update { it.copy(catalogDirty = false, lastSuccessfulBackupMs = 0, initialBackupDone = false) }
        repository.record(EventType.BACKUP_DELETED, code = "ALL")
        return Outcome.Success(deleted)
    }

    /** Deletes uploaded parts of abandoned objects, stale ciphertext files and old events. */
    suspend fun cleanUp(maxFileAgeMs: Long = STALE_FILE_MS) {
        for (entity in database.backup().objectsInState(ObjectState.DELETE_PENDING)) {
            val parts = database.backup().parts(entity.objectId).filter { it.messageId != 0L }
            val allDeleted = parts.groupBy { it.chatId }
                .all { (chatId, inChat) -> gateway.delete(chatId, inChat.map { it.messageId }) is Outcome.Success }
            if (allDeleted) database.backup().deleteObject(entity.objectId)
        }
        val needed = database.backup().objectsInState(ObjectState.PENDING)
            .flatMap { database.backup().parts(it.objectId) }
            .filter { it.state == PartState.PREPARED }
            .map { it.fileName }
            .toSet()
        val now = clock()
        outgoingDirectory.listFiles().orEmpty()
            .filter { file ->
                val age = now - file.lastModified()
                // A file still being written keeps a fresh timestamp, so it is never removed.
                age > maxFileAgeMs || (file.name !in needed && age > MIN_FILE_AGE_MS)
            }
            .forEach { it.delete() }
        thumbnails.retainOnly(database.backup().allObjects().mapTo(HashSet()) { it.objectId })
        database.remoteTasks().deleteOrphanedInventory()
        database.remoteTasks().deleteOrphanedResults()
    }

    /** Lightweight check that recently completed uploads are still present and the same size. */
    suspend fun verifyRecent(limit: Int = 25): Int {
        var missing = 0
        val recent = database.backup().completeObjects().filter { it.remoteAvailability.isUsable }
            .sortedByDescending { it.completedAtMs ?: 0 }.take(limit)
        for (entity in recent) {
            var intact = true
            for (part in database.backup().parts(entity.objectId)) {
                val result = gateway.getDocument(part.chatId, part.messageId)
                if (result is Outcome.Failure) {
                    if (result.error != AppError.RemoteMessageDeleted) throw AppException(result.error)
                    onRemoteDeleted(part.chatId, part.messageId)
                    intact = false
                    missing++
                    break
                }
                val document = (result as Outcome.Success).value
                if (document == null) {
                    onRemoteDeleted(part.chatId, part.messageId)
                    intact = false
                    missing++
                    break
                }
                if (document.sizeBytes != part.ciphertextSize) {
                    repository.setRemoteAvailability(entity.objectId, RemoteAvailability.CORRUPTED)
                    intact = false
                    missing++
                    break
                }
            }
            if (intact) repository.setRemoteAvailability(entity.objectId, RemoteAvailability.AVAILABLE)
        }
        return missing
    }

    suspend fun onRemoteDeleted(chatId: Long, messageId: Long) {
        val part = database.backup().partByMessage(chatId, messageId) ?: return
        val entity = database.backup().getObject(part.objectId) ?: return
        if (entity.state != ObjectState.COMPLETE) return
        database.backup().setPartState(part.objectId, part.partIndex, PartState.MISSING)
        repository.setRemoteAvailability(part.objectId, RemoteAvailability.MISSING)
    }

    private companion object {
        const val STALE_FILE_MS = 24 * 60 * 60 * 1000L
        const val MIN_FILE_AGE_MS = 60 * 60 * 1000L
    }
}
