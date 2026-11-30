package app.ptgallery.backup

import androidx.room.withTransaction
import app.ptgallery.common.backup.BackupStateMachine
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.model.WaitReason
import app.ptgallery.data.db.Availability
import app.ptgallery.data.db.BackupEventEntity
import app.ptgallery.data.db.EventType
import app.ptgallery.data.db.LocalMediaEntity
import app.ptgallery.data.db.ObjectState
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.db.UploadQueueEntity
import app.ptgallery.data.settings.SettingsStore

/**
 * Owner of backup state. Every status change goes through [BackupStateMachine] and updates
 * the queue row and the gallery row in the same transaction.
 */
class BackupRepository(
    private val database: PtgDatabase,
    private val settings: SettingsStore,
    private val clock: () -> Long,
) {
    private val media get() = database.localMedia()
    private val queue get() = database.queue()

    /** @return how many items were newly queued. */
    suspend fun enqueue(keys: List<String>, userInitiated: Boolean): Int = database.withTransaction {
        var queued = 0
        val now = clock()
        for (key in keys) {
            val item = media.get(key) ?: continue
            if (item.availability != Availability.AVAILABLE) continue
            // An excluded item is only uploaded if the user lifts the exclusion first.
            if (item.excluded) continue
            val existing = queue.get(key)
            if (existing != null && existing.status != BackupStatus.DISCOVERED) {
                if (userInitiated && !existing.status.isActive) {
                    // "Backup now" on a queued, paused or failed item restarts it with priority.
                    moveLocked(item, BackupStatus.QUEUED)
                    queue.upsert(
                        existing.copy(
                            status = BackupStatus.QUEUED, userInitiated = true, attemptCount = 0, nextAttemptAtMs = 0,
                            waitReason = null, errorCode = null, updatedAtMs = now,
                        ),
                    )
                    queued++
                }
                continue
            }
            if (existing == null && !userInitiated && item.status != BackupStatus.DISCOVERED) continue
            moveLocked(item, BackupStatus.QUEUED)
            queue.upsert(
                UploadQueueEntity(
                    mediaKey = key, status = BackupStatus.QUEUED, userInitiated = userInitiated,
                    enqueuedAtMs = now, updatedAtMs = now, bytesTotal = item.sizeBytes,
                ),
            )
            queued++
        }
        queued
    }

    /** Queues new and changed media according to the automatic backup preferences. */
    suspend fun enqueueEligible(): Int {
        val current = settings.current()
        if (!current.cloudBackupEnabled) return 0
        val buckets = current.autoBackupBucketIds
        val keys = media.unqueued().filter { buckets.isEmpty() || it.bucketId in buckets }.map { it.mediaKey }
        return keys.chunked(500).sumOf { enqueue(it, userInitiated = false) }
    }

    /** Moves an item, validating the transition. Must run inside a transaction. */
    private suspend fun moveLocked(item: LocalMediaEntity, to: BackupStatus, objectId: String? = item.backupObjectId) {
        // An already backed-up item that is queued again keeps pointing at its current version.
        val from = item.status
        val allowed = BackupStateMachine.canTransition(from, to) ||
            // A user may explicitly re-queue from any resting state.
            (to == BackupStatus.QUEUED && !from.isActive)
        check(allowed) { "Illegal backup transition $from -> $to" }
        media.setBackupState(item.mediaKey, to, objectId)
    }

    /**
     * Applies a status to both rows. Returns false, changing nothing, if the entry has gone
     * or the user paused or removed it in the meantime.
     */
    suspend fun transition(
        key: String,
        to: BackupStatus,
        waitReason: WaitReason? = null,
        errorCode: String? = null,
        attemptCount: Int? = null,
        nextAttemptAtMs: Long? = null,
        objectId: String? = null,
    ): Boolean = database.withTransaction {
        val entry = queue.get(key) ?: return@withTransaction false
        val item = media.get(key) ?: return@withTransaction false
        if (entry.status == BackupStatus.PAUSED || entry.status == BackupStatus.DISCOVERED) {
            return@withTransaction false
        }
        BackupStateMachine.requireTransition(entry.status, to)
        media.setBackupState(key, to, item.backupObjectId)
        queue.upsert(
            entry.copy(
                status = to,
                waitReason = waitReason,
                errorCode = errorCode,
                attemptCount = attemptCount ?: entry.attemptCount,
                nextAttemptAtMs = nextAttemptAtMs ?: entry.nextAttemptAtMs,
                objectId = objectId ?: entry.objectId,
                updatedAtMs = clock(),
            ),
        )
        true
    }

    /**
     * The only way an item becomes BACKED_UP: the object must be complete, meaning every
     * part was confirmed by Telegram and its remote reference is stored.
     */
    suspend fun markBackedUp(key: String, objectId: String) = database.withTransaction {
        val target = checkNotNull(database.backup().getObject(objectId))
        check(target.state == ObjectState.COMPLETE) { "Object is not complete" }
        val item = media.get(key) ?: return@withTransaction
        val entry = queue.get(key)
        if (entry != null) BackupStateMachine.requireTransition(entry.status, BackupStatus.BACKED_UP)
        media.setBackupState(key, BackupStatus.BACKED_UP, objectId)
        queue.delete(item.mediaKey)
    }

    /** Re-checks that a pending object really has every part before declaring it complete. */
    suspend fun completeObject(objectId: String) = database.withTransaction {
        val backup = database.backup()
        val target = checkNotNull(backup.getObject(objectId))
        val parts = backup.parts(objectId)
        check(
            parts.size == target.partCount && parts.map { it.partIndex } == (0 until target.partCount).toList() &&
                parts.all { it.state == app.ptgallery.data.db.PartState.CONFIRMED && it.messageId != 0L },
        ) { "Cannot complete an object with unconfirmed parts" }
        backup.setObjectState(objectId, ObjectState.COMPLETE, clock())
        settings.update { it.copy(catalogDirty = true) }
    }

    suspend fun pause(key: String) = database.withTransaction {
        val entry = queue.get(key) ?: return@withTransaction
        if (entry.status == BackupStatus.DISCOVERED) return@withTransaction
        val item = media.get(key) ?: return@withTransaction
        media.setBackupState(key, BackupStatus.PAUSED, item.backupObjectId)
        queue.upsert(entry.copy(status = BackupStatus.PAUSED, waitReason = WaitReason.USER_PAUSED, updatedAtMs = clock()))
    }

    /** Resume a paused item, or manually retry a failed one. */
    suspend fun resume(key: String) = database.withTransaction {
        val entry = queue.get(key) ?: return@withTransaction
        if (entry.status.isActive || entry.status == BackupStatus.DISCOVERED) return@withTransaction
        val item = media.get(key) ?: return@withTransaction
        media.setBackupState(key, BackupStatus.QUEUED, item.backupObjectId)
        queue.upsert(
            entry.copy(
                status = BackupStatus.QUEUED, waitReason = null, errorCode = null, attemptCount = 0,
                nextAttemptAtMs = 0, updatedAtMs = clock(),
            ),
        )
    }

    suspend fun retryAllFailed() {
        queue.all().filter { it.status.isFailed }.forEach { resume(it.mediaKey) }
    }

    /**
     * Cancels and removes from the queue. The hidden row stays so that automatic backup does
     * not immediately add the item back; "Backup now" or a content change clears it.
     */
    suspend fun removeFromQueue(key: String) = database.withTransaction {
        val entry = queue.get(key) ?: return@withTransaction
        val item = media.get(key)
        if (item == null) {
            queue.delete(key)
            return@withTransaction
        }
        val previous = item.backupObjectId?.let { database.backup().getObject(it) }
        val restingState =
            if (previous?.state == ObjectState.COMPLETE && previous.plaintextSha256 == item.contentSha256) {
                BackupStatus.BACKED_UP
            } else {
                BackupStatus.DISCOVERED
            }
        media.setBackupState(key, restingState, item.backupObjectId)
        if (restingState == BackupStatus.BACKED_UP) {
            queue.delete(key)
        } else {
            queue.upsert(entry.copy(status = BackupStatus.DISCOVERED, waitReason = null, errorCode = null, updatedAtMs = clock()))
        }
        // Half-uploaded versions are cleaned up (including their remote parts) later.
        database.backup().objectsForMedia(key).filter { it.state == ObjectState.PENDING }
            .forEach { database.backup().setObjectState(it.objectId, ObjectState.DELETE_PENDING, null) }
    }

    suspend fun setExcluded(keys: List<String>, excluded: Boolean) {
        database.withTransaction {
            media.setExcluded(keys, excluded)
            if (excluded) {
                keys.forEach { removeFromQueue(it) }
            }
            keys.forEach { key ->
                val entry = queue.get(key)
                if (entry?.status == BackupStatus.DISCOVERED) queue.delete(key)
            }
        }
    }

    suspend fun setPaused(paused: Boolean) = settings.update { it.copy(queuePaused = paused) }

    /** At the start of a run nothing is actually in flight, so stale active states are re-queued. */
    suspend fun recoverInterrupted() = database.withTransaction {
        queue.all().filter { it.status.isActive }.forEach { entry ->
            val recovered = BackupStateMachine.recoverAfterProcessDeath(entry.status)
            media.setBackupState(entry.mediaKey, recovered, media.get(entry.mediaKey)?.backupObjectId)
            queue.upsert(entry.copy(status = recovered, updatedAtMs = clock()))
        }
    }

    /** Records why every runnable entry is waiting, so the queue can explain itself. */
    suspend fun markAllWaiting(reason: WaitReason) = database.withTransaction {
        val now = clock()
        queue.all()
            .filter { it.status == BackupStatus.QUEUED || it.status.isWaiting }
            .forEach { entry ->
                val to = reason.status()
                if (to == BackupStatus.QUEUED || entry.status != to || entry.waitReason != reason) {
                    media.setBackupState(entry.mediaKey, to, media.get(entry.mediaKey)?.backupObjectId)
                    queue.upsert(entry.copy(status = to, waitReason = reason, updatedAtMs = now))
                }
            }
    }

    suspend fun record(type: EventType, objectId: String? = null, code: String? = null, bytes: Long = 0, onMobile: Boolean = false) {
        database.events().insert(BackupEventEntity(0, clock(), type, objectId, code, bytes, onMobile))
        database.events().trim(MAX_EVENTS)
    }

    private companion object {
        const val MAX_EVENTS = 2_000
    }
}
