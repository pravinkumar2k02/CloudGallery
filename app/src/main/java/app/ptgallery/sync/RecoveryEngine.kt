package app.ptgallery.sync

import androidx.room.withTransaction
import app.ptgallery.backup.BackupMaintenance
import app.ptgallery.backup.BackupRepository
import app.ptgallery.backup.EnqueueResult
import app.ptgallery.backup.metadata
import app.ptgallery.common.backup.BackupSizeLimit
import app.ptgallery.common.backup.SizeEligibility
import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.common.error.Outcome
import app.ptgallery.common.io.Hashing
import app.ptgallery.common.io.toHex
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.model.LocalAvailability
import app.ptgallery.common.model.RemoteAvailability
import app.ptgallery.common.recovery.LocalCopy
import app.ptgallery.common.recovery.RecoveryCategory
import app.ptgallery.common.recovery.RecoveryClassifier
import app.ptgallery.common.recovery.RecoveryNote
import app.ptgallery.common.recovery.RecoveryVerdict
import app.ptgallery.common.recovery.RepairAction
import app.ptgallery.common.telegram.RemoteDocument
import app.ptgallery.common.telegram.RemoteNaming
import app.ptgallery.common.telegram.TelegramGateway
import app.ptgallery.crypto.CatalogPart
import app.ptgallery.data.db.BackupObjectEntity
import app.ptgallery.data.db.LocalMediaEntity
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.db.RecoveryActionState
import app.ptgallery.data.db.RecoveryItemEntity
import app.ptgallery.data.db.RemoteTaskKind
import app.ptgallery.data.db.RemoteTaskPhase
import app.ptgallery.data.media.MediaAccess
import app.ptgallery.data.media.MediaScanner
import app.ptgallery.data.media.MediaSource
import app.ptgallery.data.network.NetworkLeases
import app.ptgallery.data.network.NetworkStatusProvider
import app.ptgallery.data.settings.DuplicatePolicy
import app.ptgallery.data.settings.SettingsStore
import app.ptgallery.preview.ThumbnailStore
import app.ptgallery.restore.RemoteCatalogService
import app.ptgallery.restore.RestoreEngine
import app.ptgallery.restore.VaultCache
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** What happened when stale entries were removed. */
data class RemovalResult(val removed: Int, val error: AppError? = null)

/**
 * Compares this phone, the index and Telegram: finds backups whose originals are gone, backups
 * Telegram lost, backups the index didn't know about, and files that aren't backed up. A lost
 * or damaged index is rebuilt from the encrypted headers of the uploaded parts.
 */
class RecoveryEngine(
    database: PtgDatabase,
    repository: BackupRepository,
    gateway: TelegramGateway,
    catalogs: RemoteCatalogService,
    private val restorer: RestoreEngine,
    network: NetworkStatusProvider,
    settings: SettingsStore,
    leases: NetworkLeases,
    secrets: PendingSecrets,
    private val media: MediaSource,
    private val scanner: MediaScanner,
    private val maintenance: BackupMaintenance,
    private val thumbnails: ThumbnailStore,
    clock: () -> Long,
    authTimeoutMs: Long = 45_000,
) : RemoteTaskEngine(
    RemoteTaskKind.RECOVERY, database, repository, gateway, catalogs, restorer, network, settings, leases, secrets,
    clock, authTimeoutMs,
) {
    override suspend fun Run.step(phase: RemoteTaskPhase): RemoteTaskPhase = when (phase) {
        RemoteTaskPhase.CONNECT -> {
            connect()
            RemoteTaskPhase.LOCAL_SCAN
        }

        RemoteTaskPhase.LOCAL_SCAN -> {
            scanDevice()
            RemoteTaskPhase.LIST
        }

        RemoteTaskPhase.LIST -> {
            list()
            RemoteTaskPhase.CATALOG
        }

        RemoteTaskPhase.CATALOG -> {
            openCatalogs()
            RemoteTaskPhase.DISCOVER
        }

        RemoteTaskPhase.DISCOVER -> {
            discover()
            RemoteTaskPhase.VERIFY
        }

        RemoteTaskPhase.VERIFY -> {
            verify()
            RemoteTaskPhase.CLASSIFY
        }

        RemoteTaskPhase.CLASSIFY -> {
            classifyDeviceOnly()
            finishScan()
            RemoteTaskPhase.DONE
        }

        // Only the sync fetches previews ahead of time.
        RemoteTaskPhase.PREVIEWS, RemoteTaskPhase.DONE -> RemoteTaskPhase.DONE
    }

    private suspend fun Run.scanDevice() {
        val scanned = media.access() != MediaAccess.NONE && try {
            scanner.scan()
            true
        } catch (e: AppException) {
            if (e.error != AppError.MediaPermissionRevoked && e.error != AppError.MediaUnreadable) throw e
            false
        }
        summarize { it.copy(localScanned = scanned) }
    }

    /** Rebuilds backups the index doesn't know, from the first bytes of one part of each. */
    private suspend fun Run.discover() {
        val parts = HashMap<String, HashMap<Int, RemoteDocument>>()
        for (document in inventory().values.sortedByDescending { it.messageId }) {
            val parsed = RemoteNaming.parse(document.fileName) as? RemoteNaming.Parsed.MediaPart ?: continue
            // Newest first: a later re-upload of the same part replaces older attempts.
            parts.getOrPut(parsed.objectId) { HashMap() }.putIfAbsent(parsed.partIndex, document)
        }
        val known = database.backup().allObjects().mapTo(HashSet()) { it.objectId }
        val deleted = database.tombstones().all().mapTo(HashSet()) { it.objectId }
        val unknown = parts.keys.filter { it !in known && it !in deleted }.sorted()
        val done = task().lastKey
        update { task -> task.copy(total = unknown.size, processed = unknown.count { it <= done }) }
        VaultCache().use { cache ->
            for (objectId in unknown) {
                if (objectId <= done) continue
                checkpoint()
                requireNetwork()
                discoverOne(objectId, parts.getValue(objectId), cache)
                summarize { it.copy(checked = it.checked + 1) }
                update { it.copy(lastKey = objectId, processed = it.processed + 1) }
            }
        }
        val summary = summary()
        val nothingReadable = summary.catalogs == 0 && summary.discovered.isEmpty() &&
            database.backup().completeObjects().isEmpty()
        // If nothing opened because of the key, say so rather than reporting an empty backup.
        if (nothingReadable && summary.locked > 0) {
            val error = keyError()
            // With the right key the indexes are tried again first, which also brings albums.
            summarize { it.copy(locked = 0, deviceBound = 0, unreadable = 0, incomplete = 0) }
            update { it.copy(phase = RemoteTaskPhase.CATALOG, lastKey = "", processed = 0) }
            throw AppException(error)
        }
    }

    private suspend fun Run.discoverOne(objectId: String, documents: Map<Int, RemoteDocument>, cache: VaultCache) {
        var deviceBoundHeader = false
        try {
            val sample = documents[0] ?: documents.values.first()
            val description = catalogs.describePart(sample) { header ->
                deviceBoundHeader = header.keySlots.isEmpty()
                catalogs.vaultFor(header, secret, cache)
            }
            val header = description.header
            if (header.objectId.toHex() != objectId) throw AppException(AppError.CorruptedData)
            if ((0 until header.partCount).any { it !in documents }) {
                summarize { it.copy(incomplete = it.incomplete + 1) }
                return
            }
            val rebuilt = description.backup.copy(
                preview = null,
                parts = (0 until header.partCount).map { index ->
                    val document = documents.getValue(index)
                    // The ciphertext hash is unknown; authenticated decryption still verifies content.
                    CatalogPart(
                        index, document.chatId, document.messageId, document.remoteFileId, document.uniqueId,
                        document.fileName, document.sizeBytes, "",
                    )
                },
            )
            checkpoint()
            if (catalogs.importDiscovered(rebuilt, header.vaultId.toHex(), rebuilt.parts.first().chatId)) {
                description.backup.preview?.decode()?.let { thumbnails.put(objectId, it) }
                summarize { it.copy(discovered = it.discovered + objectId) }
            }
        } catch (e: AppException) {
            when (e.error) {
                // Header key slots are absent for device-bound backups.
                AppError.VaultLocked, AppError.WrongRecoverySecret -> {
                    val bound = deviceBoundHeader
                    summarize {
                        it.copy(locked = it.locked + 1, deviceBound = it.deviceBound + if (bound) 1 else 0)
                    }
                }
                AppError.CorruptedData, AppError.CatalogCorrupted, AppError.RemoteMessageDeleted, AppError.MissingChunk,
                is AppError.UnsupportedFormat,
                -> summarize { it.copy(unreadable = it.unreadable + 1) }

                else -> throw e
            }
        }
    }

    /** What the checks of one run share, so that each doesn't read the whole table again. */
    private class Index(backups: List<BackupObjectEntity>) {
        val availability = HashMap<String, RemoteAvailability>().apply { backups.forEach { put(it.objectId, it.remoteAvailability) } }
        private val newer = backups.filter { it.previousObjectId != null }.groupBy({ it.previousObjectId!! }, { it.objectId })
        private val byContent = backups.groupBy({ it.plaintextSha256 }, { it.objectId })

        private fun usable(id: String) = availability[id]?.isUsable == true

        fun supersededByUsable(backup: BackupObjectEntity) = newer[backup.objectId].orEmpty().any(::usable)

        fun contentHeldElsewhere(backup: BackupObjectEntity) =
            byContent[backup.plaintextSha256].orEmpty().any { it != backup.objectId && usable(it) }
    }

    /** Checks each backup against Telegram and this phone, and records its result straight away. */
    private suspend fun Run.verify() {
        val inventory = inventory()
        val backups = database.backup().completeObjects()
        val index = Index(backups)
        // Newer versions first, so an older one knows whether it has a usable successor.
        val ordered = backups.sortedBy(::verifyKey)
        val done = task().lastKey
        val discovered = summary().discovered.toHashSet()
        val localScanned = summary().localScanned
        update { task -> task.copy(total = ordered.size, processed = ordered.count { verifyKey(it) <= done }) }
        for (backup in ordered) {
            val key = verifyKey(backup)
            if (key <= done) continue
            checkpoint()
            val availability = reconcile(backup, inventory)
            index.availability[backup.objectId] = availability
            val copies = identicalCopies(backup)
            checkpoint()
            if (availability.isUsable) link(backup, copies)
            val current = database.backup().getObject(backup.objectId)
            if (current != null) {
                val found = backup.objectId in discovered
                val verdict = assess(current, availability, copies, index, found, localScanned)
                if (verdict != null) database.remoteTasks().upsertResults(listOf(itemFor(runId, current, copies, verdict)))
            }
            summarize {
                it.copy(
                    checked = it.checked + 1,
                    missing = it.missing + if (availability == RemoteAvailability.MISSING) 1 else 0,
                    corrupted = it.corrupted + if (availability == RemoteAvailability.CORRUPTED) 1 else 0,
                )
            }
            update { it.copy(lastKey = key, processed = it.processed + 1) }
        }
    }

    private fun verifyKey(backup: BackupObjectEntity) =
        String.format(Locale.ROOT, "%010d:%s", Int.MAX_VALUE - backup.version, backup.objectId)

    /** Files on this phone with exactly the backup's bytes, hashing only same-sized ones. */
    private suspend fun Run.identicalCopies(backup: BackupObjectEntity): List<LocalMediaEntity> =
        database.localMedia().withSize(backup.plaintextSize).filter { candidate ->
            checkpoint()
            verifiedSha(candidate) == backup.plaintextSha256
        }

    /** The content hash of a file as it is now, from the cache while the file is unchanged. */
    private suspend fun verifiedSha(candidate: LocalMediaEntity): String? {
        val context = currentCoroutineContext()
        return try {
            val stamp = media.stamp(candidate.uri, candidate.origin)?.encode() ?: return null
            candidate.contentSha256?.takeIf { it.isNotEmpty() && candidate.fingerprintStamp == stamp }
                ?: media.open(candidate.uri, candidate.origin).use { opened ->
                    Hashing.fingerprint(opened.stream, Long.MAX_VALUE) { context.ensureActive() }.sha256
                }.also { database.localMedia().setFingerprint(candidate.mediaKey, it, stamp) }
        } catch (_: AppException) {
            null
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    private suspend fun link(backup: BackupObjectEntity, copies: List<LocalMediaEntity>) = database.withTransaction {
        for (copy in copies) {
            val item = database.localMedia().get(copy.mediaKey) ?: continue
            val unsettled = item.status == BackupStatus.DISCOVERED || item.status == BackupStatus.REMOTE_DELETED
            if (unsettled && database.queue().get(item.mediaKey) == null) {
                database.localMedia().setBackupState(item.mediaKey, BackupStatus.BACKED_UP, backup.objectId)
            }
        }
        val origin = backup.mediaKey?.let { database.localMedia().get(it) }
        if (origin == null) copies.firstOrNull()?.let { database.backup().setMediaKey(backup.objectId, it.mediaKey) }
    }

    /** @return null if nothing is reported for this backup. */
    private suspend fun assess(
        backup: BackupObjectEntity,
        availability: RemoteAvailability,
        copies: List<LocalMediaEntity>,
        index: Index,
        discovered: Boolean,
        localScanned: Boolean,
    ): RecoveryVerdict? {
        // An older version of an item is just history once a newer one is usable, and a lost
        // copy of content another backup still holds needs nothing.
        if (index.supersededByUsable(backup)) return null
        if (!availability.isUsable && index.contentHeldElsewhere(backup)) return null
        val local = localCopy(backup, copies, rowsFor(backup), localScanned)
        val verdict = if (local == null) {
            // The file here has changed since: this version exists only in the backup, if at all.
            if (availability.isUsable) {
                RecoveryVerdict(RecoveryCategory.PROTECTED)
            } else {
                val note = if (availability == RemoteAvailability.CORRUPTED) RecoveryNote.REMOTE_CORRUPTED else RecoveryNote.NONE
                RecoveryVerdict(RecoveryCategory.UNRECOVERABLE, note)
            }
        } else {
            RecoveryClassifier.classifyBackup(availability, local, discovered) ?: return null
        }
        val copy = preferred(copies)
        if (verdict.category != RecoveryCategory.BACKUP_MISSING || copy == null) return verdict
        return blocker(copy)?.let { verdict.copy(note = it) } ?: verdict
    }

    private suspend fun itemFor(
        runId: String,
        backup: BackupObjectEntity,
        copies: List<LocalMediaEntity>,
        verdict: RecoveryVerdict,
    ): RecoveryItemEntity = RecoveryItemEntity(
        runId = runId,
        itemKey = "o:${backup.objectId}",
        category = verdict.category,
        note = verdict.note,
        objectId = backup.objectId,
        mediaKey = preferred(copies)?.mediaKey ?: rowsFor(backup).firstOrNull()?.mediaKey,
        sizeBytes = backup.plaintextSize,
        takenAtMs = backup.metadata().dateTakenMs.takeIf { it > 0 } ?: backup.createdAtMs,
        createdAtMs = clock(),
    )

    private fun preferred(copies: List<LocalMediaEntity>) = copies.firstOrNull { !it.excluded } ?: copies.firstOrNull()

    /** This phone's records for a backup: files linked to it and the file it was made from. */
    private suspend fun rowsFor(backup: BackupObjectEntity): List<LocalMediaEntity> =
        (database.localMedia().linkedTo(backup.objectId) +
            listOfNotNull(backup.mediaKey?.let { database.localMedia().get(it) })).distinctBy { it.mediaKey }

    /** @return null when this phone has the file it came from, but its content has changed. */
    private fun localCopy(
        backup: BackupObjectEntity,
        copies: List<LocalMediaEntity>,
        rows: List<LocalMediaEntity>,
        localScanned: Boolean,
    ): LocalCopy? = when {
        copies.isNotEmpty() -> LocalCopy.PRESENT
        rows.any { it.availability == LocalAvailability.DELETED } -> LocalCopy.DELETED
        rows.any { it.availability != LocalAvailability.AVAILABLE } -> LocalCopy.NOT_VISIBLE
        rows.isNotEmpty() -> null
        // It came from this phone and its record is gone, which only happens after a full scan.
        backup.mediaKey != null -> LocalCopy.DELETED
        localScanned && media.access() == MediaAccess.FULL -> LocalCopy.NEVER_SEEN
        else -> LocalCopy.NOT_VISIBLE
    }

    /** Why a file on this phone can't be backed up (again) right now, if anything. */
    private suspend fun blocker(item: LocalMediaEntity): RecoveryNote? {
        if (item.excluded) return RecoveryNote.EXCLUDED
        val entry = database.queue().get(item.mediaKey)
        if (entry != null && (entry.status.isPending || entry.status == BackupStatus.PAUSED)) return RecoveryNote.ALREADY_QUEUED
        return when (BackupSizeLimit.evaluate(item.sizeBytes, settings.current().maxBackupFileBytes)) {
            SizeEligibility.ELIGIBLE -> null
            SizeEligibility.EXCEEDS_LIMIT -> RecoveryNote.EXCEEDS_SIZE_LIMIT
            SizeEligibility.UNKNOWN_SIZE -> RecoveryNote.SIZE_UNKNOWN
        }
    }

    /** Files on this phone that no usable backup holds. */
    private suspend fun Run.classifyDeviceOnly() {
        val backups = database.backup().completeObjects().associateBy { it.objectId }
        val held = backups.values.filter { it.remoteAvailability.isUsable }
            .mapTo(HashSet()) { it.plaintextSha256 to it.plaintextSize }
        val reported = database.remoteTasks().results(runId)
            .filter { it.category == RecoveryCategory.BACKUP_MISSING }.mapNotNullTo(HashSet()) { it.mediaKey }
        val items = database.localMedia().snapshot().filter { it.availability == LocalAvailability.AVAILABLE }
            .sortedBy { it.mediaKey }
        val done = task().lastKey
        update { task -> task.copy(total = items.size, processed = items.count { it.mediaKey <= done }) }
        for (batch in items.filter { it.mediaKey > done }.chunked(BATCH)) {
            checkpoint()
            val results = batch.mapNotNull { item ->
                val linked = item.backupObjectId?.let(backups::get)
                val covered = item.mediaKey in reported ||
                    (linked != null && linked.remoteAvailability.isUsable && item.status.hasRemoteCopy) ||
                    (item.contentSha256 != null && (item.contentSha256 to item.sizeBytes) in held)
                if (covered) {
                    null
                } else {
                    RecoveryItemEntity(
                        runId = runId, itemKey = "m:${item.mediaKey}", category = RecoveryCategory.NOT_BACKED_UP,
                        note = blocker(item) ?: RecoveryNote.NONE, objectId = null, mediaKey = item.mediaKey,
                        sizeBytes = item.sizeBytes, takenAtMs = item.takenAtMs, createdAtMs = clock(),
                    )
                }
            }
            checkpoint()
            database.remoteTasks().upsertResults(results)
            summarize { it.copy(checked = it.checked + batch.size) }
            update { it.copy(lastKey = batch.last().mediaKey, processed = it.processed + batch.size) }
        }
    }

    private suspend fun Run.finishScan() {
        // Rebuilt entries must reach the index.
        if (summary().discovered.isNotEmpty()) catalogs.markCatalogDirty()
        val usable = database.backup().completeObjects().count { it.remoteAvailability.isUsable }
        summarize { it.copy(backups = usable) }
    }

    /** What the user can do with one result now. Actions already taken aren't offered again. */
    fun actionsFor(item: RecoveryItemEntity): Set<RepairAction> =
        if (item.actionState != null) emptySet() else RecoveryClassifier.actions(RecoveryVerdict(item.category, item.note))

    private suspend fun actionable(keys: Collection<String>, vararg actions: RepairAction): List<RecoveryItemEntity> {
        val runId = current()?.runId ?: return emptyList()
        return keys.chunked(BATCH).flatMap { database.remoteTasks().resultsByKey(runId, it) }
            .filter { item -> actionsFor(item).any { it in actions } }
    }

    private suspend fun mark(items: List<RecoveryItemEntity>, state: RecoveryActionState) {
        items.groupBy { it.runId }.forEach { (runId, group) ->
            group.map { it.itemKey }.chunked(BATCH)
                .forEach { database.remoteTasks().setActionState(runId, it, state.name) }
        }
    }

    /** "Restore to device": download and export to the gallery. Call only after confirmation. */
    suspend fun restoreItems(keys: Collection<String>, removeLocation: Boolean, policy: DuplicatePolicy): Int {
        val items = actionable(keys, RepairAction.RESTORE).filter { it.objectId != null }
        restorer.enqueueExport(items.mapNotNull { it.objectId }, removeLocation, policy)
        mark(items, RecoveryActionState.RESTORE_QUEUED)
        return items.size
    }

    /** Backs up (again) local files, applying every current policy. */
    suspend fun backUpItems(keys: Collection<String>): EnqueueResult {
        var total = EnqueueResult()
        val queued = ArrayList<RecoveryItemEntity>()
        for (item in actionable(keys, RepairAction.BACK_UP, RepairAction.BACK_UP_AGAIN)) {
            val mediaKey = item.mediaKey ?: continue
            val result = repository.enqueueDetailed(listOf(mediaKey), userInitiated = true)
            if (result.queued > 0) queued += item
            total += result
        }
        mark(queued, RecoveryActionState.BACKUP_QUEUED)
        return total
    }

    /** Removes entries that can't be recovered from anywhere. Call only after confirmation. */
    suspend fun removeItems(keys: Collection<String>): RemovalResult {
        val removed = ArrayList<RecoveryItemEntity>()
        var failure: AppError? = null
        for (item in actionable(keys, RepairAction.REMOVE_ENTRY)) {
            val objectId = item.objectId ?: continue
            when (val outcome = maintenance.removeStaleEntry(objectId)) {
                is Outcome.Success -> removed += item
                is Outcome.Failure -> failure = outcome.error
            }
        }
        mark(removed, RecoveryActionState.REMOVED)
        return RemovalResult(removed.size, failure)
    }

    private companion object {
        const val BATCH = 200
    }
}
