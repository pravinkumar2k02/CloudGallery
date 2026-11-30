package app.ptgallery.backup

import androidx.room.withTransaction
import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.common.error.Outcome
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.telegram.RemoteNaming
import app.ptgallery.common.telegram.TelegramGateway
import app.ptgallery.data.db.BackupObjectEntity
import app.ptgallery.data.db.EventType
import app.ptgallery.data.db.ObjectState
import app.ptgallery.data.db.PartState
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.db.TombstoneEntity
import app.ptgallery.data.settings.SettingsStore
import java.io.File

/** Deleting backups, cleaning up leftovers and spot-checking what Telegram still holds. */
class BackupMaintenance(
    private val database: PtgDatabase,
    private val repository: BackupRepository,
    private val gateway: TelegramGateway,
    private val settings: SettingsStore,
    private val outgoingDirectory: File,
    private val clock: () -> Long,
) {
    /**
     * Deletes the Telegram copies (all versions) behind the given objects. Device originals
     * are never touched. Affected items are marked REMOTE_DELETED, which automatic backup
     * leaves alone, so they are not silently uploaded again.
     */
    suspend fun deleteFromBackup(objectIds: Collection<String>): Outcome<Int> {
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
            database.localMedia().snapshot().filter { it.backupObjectId in doomed.keys }.forEach { item ->
                database.queue().delete(item.mediaKey)
                database.localMedia().setBackupState(item.mediaKey, BackupStatus.REMOTE_DELETED, null)
            }
            doomed.keys.forEach {
                database.restore().delete(it)
                database.backup().deleteObject(it)
            }
        }
        settings.update { it.copy(catalogDirty = true) }
        doomed.keys.forEach { repository.record(EventType.BACKUP_DELETED, it) }
        return Outcome.Success(doomed.size)
    }

    /**
     * Removes every message this app created in the destination chats, including catalogs.
     * Irreversible: afterwards nothing can be restored.
     */
    suspend fun deleteAllRemoteBackups(onProgress: suspend (Int) -> Unit = {}): Outcome<Int> {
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
            (ObjectState.entries.flatMap { backup.objectsInState(it) }).forEach { backup.deleteObject(it.objectId) }
            backup.clearCatalogs()
            database.restoredPeople().clear()
            database.queue().clear()
            database.localMedia().snapshot().filter { it.status != BackupStatus.DISCOVERED }.forEach {
                val next = if (it.backupObjectId != null) BackupStatus.REMOTE_DELETED else BackupStatus.DISCOVERED
                database.localMedia().setBackupState(it.mediaKey, next, null)
            }
        }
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
    }

    /** Lightweight check that recently completed uploads are still present and the same size. */
    suspend fun verifyRecent(limit: Int = 25): Int {
        var missing = 0
        val recent = database.backup().completeObjects().sortedByDescending { it.completedAtMs ?: 0 }.take(limit)
        for (entity in recent) {
            for (part in database.backup().parts(entity.objectId)) {
                val result = gateway.getDocument(part.chatId, part.messageId)
                if (result is Outcome.Failure) {
                    if (result.error == AppError.RemoteMessageDeleted) onRemoteDeleted(part.chatId, part.messageId)
                    else throw AppException(result.error)
                    continue
                }
                val document = (result as Outcome.Success).value
                if (document == null || document.sizeBytes != part.ciphertextSize) {
                    onRemoteDeleted(part.chatId, part.messageId)
                    missing++
                }
            }
        }
        return missing
    }

    suspend fun onRemoteDeleted(chatId: Long, messageId: Long) {
        val part = database.backup().partByMessage(chatId, messageId) ?: return
        val entity = database.backup().getObject(part.objectId) ?: return
        if (entity.state != ObjectState.COMPLETE) return
        database.withTransaction {
            database.backup().setPartState(part.objectId, part.partIndex, PartState.MISSING)
            database.backup().setObjectState(part.objectId, ObjectState.REMOTE_MISSING, entity.completedAtMs)
            database.localMedia().snapshot().filter { it.backupObjectId == part.objectId }.forEach {
                database.localMedia().setBackupState(it.mediaKey, BackupStatus.REMOTE_DELETED, null)
            }
        }
        settings.update { it.copy(catalogDirty = true) }
        repository.record(EventType.REMOTE_MISSING, part.objectId)
    }

    private companion object {
        const val STALE_FILE_MS = 24 * 60 * 60 * 1000L
        const val MIN_FILE_AGE_MS = 60 * 60 * 1000L
    }
}
