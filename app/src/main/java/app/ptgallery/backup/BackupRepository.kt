package app.ptgallery.backup

import androidx.room.withTransaction
import app.ptgallery.common.backup.BackupSizeLimit
import app.ptgallery.common.backup.BackupStateMachine
import app.ptgallery.common.backup.SizeEligibility
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.model.LocalAvailability
import app.ptgallery.common.model.RemoteAvailability
import app.ptgallery.common.model.WaitReason
import app.ptgallery.data.db.BackupEventEntity
import app.ptgallery.data.db.EventType
import app.ptgallery.data.db.LocalMediaEntity
import app.ptgallery.data.db.ObjectState
import app.ptgallery.data.db.PartState
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.db.UploadQueueEntity
import app.ptgallery.data.settings.SettingsStore

/** What happened to the items that were asked to be backed up. */
data class EnqueueResult(
    val queued: Int = 0,
    /** Skipped because they're larger than the backup file-size limit. */
    val tooLarge: Int = 0,
    /** Not queued because their size can't be determined. */
    val unknownSize: Int = 0,
) {
    val skipped: Int get() = tooLarge + unknownSize

    operator fun plus(other: EnqueueResult) =
        EnqueueResult(queued + other.queued, tooLarge + other.tooLarge, unknownSize + other.unknownSize)
}

/**
 * Owner of backup state. Every status change goes through [BackupStateMachine] and updates
 * the queue row and the gallery row in the same transaction.
 */
class BackupRepository(
    private val database: PtgDatabase,
    private val settings: SettingsStore,
    private val clock: () -> Long,
    private val albums: BackupAlbums = BackupAlbums(database, clock),
) {
    private val media get() = database.localMedia()
    private val queue get() = database.queue()

    /** The stable album id for the folder an item is in. */
    suspend fun albumIdFor(item: LocalMediaEntity): String =
        database.withTransaction { albums.albumFor(item).backupAlbumId }

    /** @return how many items were newly queued. */
    suspend fun enqueue(keys: List<String>, userInitiated: Boolean): Int = enqueueDetailed(keys, userInitiated).queued

    /**
     * Queues what may be backed up. Items over the size limit, or of unknown size, are marked as
     * skipped instead of being queued, whether the request is automatic or made by the user.
     */
    suspend fun enqueueDetailed(keys: List<String>, userInitiated: Boolean): EnqueueResult {
        // Read first: settings live outside the database transaction.
        val limit = settings.current().maxBackupFileBytes
        return database.withTransaction {
            var result = EnqueueResult()
            val now = clock()
            for (key in keys) {
                val item = media.get(key) ?: continue
                if (item.availability != LocalAvailability.AVAILABLE) continue
                // An excluded item is only uploaded if the user lifts the exclusion first.
                if (item.excluded) continue
                val existing = queue.get(key)
                // An upload in progress is never interrupted.
                if (existing?.status?.isActive == true) continue
                if (!item.status.hasRemoteCopy) {
                    val eligibility = BackupSizeLimit.evaluate(item.sizeBytes, limit)
                    if (eligibility != SizeEligibility.ELIGIBLE) {
                        // Automatic backup only considers items that aren't settled yet.
                        if (!userInitiated && (existing != null || item.status !in WITHOUT_BACKUP)) continue
                        if (isStoredAsIs(item)) restBackedUp(item) else result += skipLocked(item, eligibility)
                        continue
                    }
                }
                if (existing != null && existing.status != BackupStatus.DISCOVERED) {
                    if (userInitiated) {
                        // "Backup now" on a queued, paused or failed item restarts it with priority.
                        moveLocked(item, BackupStatus.QUEUED)
                        queue.upsert(
                            existing.copy(
                                status = BackupStatus.QUEUED, userInitiated = true, attemptCount = 0,
                                nextAttemptAtMs = 0, waitReason = null, errorCode = null, bytesTotal = item.sizeBytes,
                                updatedAtMs = now,
                            ),
                        )
                        result += EnqueueResult(queued = 1)
                    }
                    continue
                }
                if (existing == null && !userInitiated && item.status !in WITHOUT_BACKUP) continue
                moveLocked(item, BackupStatus.QUEUED)
                queue.upsert(
                    UploadQueueEntity(
                        mediaKey = key, status = BackupStatus.QUEUED, userInitiated = userInitiated,
                        enqueuedAtMs = now, updatedAtMs = now, bytesTotal = item.sizeBytes.coerceAtLeast(0),
                    ),
                )
                result += EnqueueResult(queued = 1)
            }
            result
        }
    }

    /** Queues new and changed media according to the automatic backup preferences. */
    suspend fun enqueueEligible(): Int {
        val current = settings.current()
        if (!current.cloudBackupEnabled) return 0
        val buckets = current.autoBackupBucketIds
        val keys = media.unqueued().filter { buckets.isEmpty() || it.bucketId in buckets }.map { it.mediaKey }
        return keys.chunked(500).sumOf { enqueue(it, userInitiated = false) }
    }

    /** After the limit changes, work that hasn't started and no longer fits is cancelled. */
    suspend fun applySizeLimit(): EnqueueResult {
        val limit = settings.current().maxBackupFileBytes
        return database.withTransaction {
            var result = EnqueueResult()
            for (entry in queue.all()) {
                if (entry.status == BackupStatus.DISCOVERED || entry.status.isActive) continue
                val item = media.get(entry.mediaKey) ?: continue
                val eligibility = BackupSizeLimit.evaluate(item.sizeBytes, limit)
                if (eligibility == SizeEligibility.ELIGIBLE) continue
                if (isStoredAsIs(item)) restBackedUp(item) else result += skipLocked(item, eligibility)
            }
            result
        }
    }

    /**
     * Checks skipped items against the current limit. Those that now fit stop being skipped and,
     * if [queueThem], are queued once each; until they're queued they're remembered, so a later
     * re-evaluation still finds them. The rest stay skipped with the right reason.
     *
     * @param onlyBuckets when not empty, only items in these folders are queued.
     */
    suspend fun reevaluateSkipped(queueThem: Boolean, onlyBuckets: Set<String> = emptySet()): EnqueueResult {
        val limit = settings.current().maxBackupFileBytes
        val eligible = database.withTransaction {
            val fits = ArrayList<LocalMediaEntity>()
            for (item in media.skipped()) {
                when (val eligibility = BackupSizeLimit.evaluate(item.sizeBytes, limit)) {
                    SizeEligibility.ELIGIBLE -> {
                        BackupStateMachine.requireTransition(item.status, BackupStatus.DISCOVERED)
                        media.liftSizeSkip(item.mediaKey)
                        fits += item
                    }

                    else -> {
                        val status = if (eligibility == SizeEligibility.EXCEEDS_LIMIT) {
                            BackupStatus.SKIPPED_SIZE_LIMIT
                        } else {
                            BackupStatus.SIZE_UNKNOWN
                        }
                        if (status != item.status) media.setBackupState(item.mediaKey, status, item.backupObjectId)
                    }
                }
            }
            fits
        }
        if (!queueThem) return EnqueueResult()
        return eligible.filter { onlyBuckets.isEmpty() || it.bucketId in onlyBuckets }
            .map { it.mediaKey }.chunked(500)
            .fold(EnqueueResult()) { total, keys -> total + enqueueDetailed(keys, userInitiated = false) }
    }

    /** How many items that were skipped now fit, but haven't been queued yet. */
    suspend fun liftedSkipCount(): Int = media.skipped().count { it.sizeSkipLifted }

    /** The engine found, just before encrypting, that an item may not be uploaded. */
    suspend fun skipForSize(key: String, eligibility: SizeEligibility) = database.withTransaction {
        val entry = queue.get(key) ?: return@withTransaction
        if (entry.status == BackupStatus.PAUSED || entry.status == BackupStatus.DISCOVERED) return@withTransaction
        val item = media.get(key) ?: return@withTransaction
        skipLocked(item, eligibility)
        Unit
    }

    /** Its current content already has a usable backup, so there's nothing to skip. */
    private suspend fun isStoredAsIs(item: LocalMediaEntity): Boolean {
        val stored = item.backupObjectId?.let { database.backup().getObject(it) } ?: return false
        return stored.state == ObjectState.COMPLETE && stored.remoteAvailability.isUsable &&
            stored.plaintextSha256 == item.contentSha256 && stored.plaintextSize == item.sizeBytes
    }

    private suspend fun restBackedUp(item: LocalMediaEntity) {
        queue.delete(item.mediaKey)
        media.setBackupState(item.mediaKey, BackupStatus.BACKED_UP, item.backupObjectId)
    }

    /** Takes the item out of the queue. A skip is not a failure. Must run inside a transaction. */
    private suspend fun skipLocked(item: LocalMediaEntity, eligibility: SizeEligibility): EnqueueResult {
        val tooLarge = eligibility == SizeEligibility.EXCEEDS_LIMIT
        val status = if (tooLarge) BackupStatus.SKIPPED_SIZE_LIMIT else BackupStatus.SIZE_UNKNOWN
        val newlySkipped = item.status != status
        queue.delete(item.mediaKey)
        // Unstarted or half-finished uploads are abandoned; clean-up removes any uploaded parts.
        database.backup().objectsForMedia(item.mediaKey).filter { it.state == ObjectState.PENDING }
            .forEach { database.backup().setObjectState(it.objectId, ObjectState.DELETE_PENDING, null) }
        BackupStateMachine.requireTransition(item.status, status)
        media.setBackupState(item.mediaKey, status, item.backupObjectId)
        if (newlySkipped && tooLarge) record(EventType.ITEM_SKIPPED_SIZE, bytes = item.sizeBytes)
        return if (tooLarge) EnqueueResult(tooLarge = 1) else EnqueueResult(unknownSize = 1)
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
    suspend fun markBackedUp(key: String, objectId: String) {
        val joinedAlbum = database.withTransaction {
            val target = checkNotNull(database.backup().getObject(objectId))
            check(target.state == ObjectState.COMPLETE) { "Object is not complete" }
            val item = media.get(key) ?: return@withTransaction false
            val entry = queue.get(key)
            if (entry != null) BackupStateMachine.requireTransition(entry.status, BackupStatus.BACKED_UP)
            media.setBackupState(key, BackupStatus.BACKED_UP, objectId)
            queue.delete(item.mediaKey)
            // Also for identical content found elsewhere: it can be in several albums.
            albums.link(item, objectId)
        }
        // The index lists album members, even when nothing new was uploaded.
        if (joinedAlbum) settings.update { it.copy(catalogDirty = true) }
    }

    /** Re-checks that a pending object really has every part before declaring it complete. */
    suspend fun completeObject(objectId: String) {
        database.withTransaction {
            val backup = database.backup()
            val target = checkNotNull(backup.getObject(objectId))
            val parts = backup.parts(objectId)
            check(
                parts.size == target.partCount && parts.map { it.partIndex } == (0 until target.partCount).toList() &&
                    parts.all { it.state == PartState.CONFIRMED && it.messageId != 0L },
            ) { "Cannot complete an object with unconfirmed parts" }
            val now = clock()
            backup.setObjectState(objectId, ObjectState.COMPLETE, now)
            backup.setRemoteAvailability(objectId, RemoteAvailability.AVAILABLE, now)
        }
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
            if (previous?.state == ObjectState.COMPLETE && previous.remoteAvailability.isUsable &&
                previous.plaintextSha256 == item.contentSha256
            ) {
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

    /**
     * Records whether Telegram still holds a backup and keeps identical files on this phone in
     * step: losing it shows them as removed from backup, finding it again as backed up. Nothing
     * is ever deleted here.
     */
    suspend fun setRemoteAvailability(objectId: String, availability: RemoteAvailability) {
        var lost = false
        var found = false
        database.withTransaction {
            val backup = database.backup()
            val entity = backup.getObject(objectId) ?: return@withTransaction
            if (entity.state != ObjectState.COMPLETE) return@withTransaction
            backup.setRemoteAvailability(objectId, availability, clock())
            if (entity.remoteAvailability == availability) return@withTransaction
            lost = entity.remoteAvailability.isUsable && !availability.isUsable
            found = !entity.remoteAvailability.isUsable && availability.isUsable
            for (item in media.linkedTo(objectId)) {
                if (!availability.isUsable && item.status.hasRemoteCopy) {
                    media.setBackupState(item.mediaKey, BackupStatus.REMOTE_DELETED, objectId)
                } else if (availability.isUsable && item.status == BackupStatus.REMOTE_DELETED &&
                    item.contentSha256 == entity.plaintextSha256 && queue.get(item.mediaKey) == null
                ) {
                    media.setBackupState(item.mediaKey, BackupStatus.BACKED_UP, objectId)
                }
            }
        }
        if (lost) record(EventType.REMOTE_MISSING, objectId)
        // The index must stop, or start again, listing it.
        if (lost || found) settings.update { it.copy(catalogDirty = true) }
    }

    suspend fun record(type: EventType, objectId: String? = null, code: String? = null, bytes: Long = 0, onMobile: Boolean = false) {
        database.events().insert(BackupEventEntity(0, clock(), type, objectId, code, bytes, onMobile))
        database.events().trim(MAX_EVENTS)
    }

    private companion object {
        const val MAX_EVENTS = 2_000

        /** Resting states automatic backup picks up; matches the query for its candidates. */
        val WITHOUT_BACKUP = setOf(BackupStatus.DISCOVERED, BackupStatus.REMOTE_DELETED)
    }
}
