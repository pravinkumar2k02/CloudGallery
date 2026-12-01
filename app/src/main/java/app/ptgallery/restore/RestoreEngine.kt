package app.ptgallery.restore

import android.annotation.SuppressLint
import app.ptgallery.backup.BackupRepository
import app.ptgallery.backup.metadata
import app.ptgallery.common.backup.NetworkDecision
import app.ptgallery.common.backup.NetworkPolicyEvaluator
import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.common.error.Outcome
import app.ptgallery.common.io.Hashing
import app.ptgallery.common.io.hexToBytes
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.model.LocalAvailability
import app.ptgallery.common.model.MediaKind
import app.ptgallery.common.model.RemoteAvailability
import app.ptgallery.common.telegram.TelegramGateway
import app.ptgallery.crypto.ObjectDecryptor
import app.ptgallery.data.db.BackupObjectEntity
import app.ptgallery.data.db.EventType
import app.ptgallery.data.db.LocalMediaEntity
import app.ptgallery.data.db.PartState
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.db.RemoteFileEntity
import app.ptgallery.data.db.RestoreJobEntity
import app.ptgallery.data.db.RestoreStatus
import app.ptgallery.data.media.MediaSource
import app.ptgallery.data.network.NetworkLeases
import app.ptgallery.data.network.NetworkStatusProvider
import app.ptgallery.data.network.toGatewayNetwork
import app.ptgallery.data.security.VaultProvider
import app.ptgallery.data.settings.DuplicatePolicy
import app.ptgallery.data.settings.SettingsStore
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface ExportResult {
    /** @param replaceImpossible "Replace" was chosen but the existing file belongs to another app. */
    data class Exported(val uri: String, val replaced: Int, val replaceImpossible: Boolean) : ExportResult
    data object SkippedDuplicate : ExportResult
    data class Failed(val error: AppError) : ExportResult
}

@SuppressLint("UsableSpace") // Deliberately conservative: never relies on the system evicting caches.
/**
 * Download, verify, decrypt into private cache storage, and (only when asked) export.
 * Ciphertext is checked against the catalog before decryption, every chunk is authenticated,
 * and plaintext becomes visible only after the whole object verified.
 */
class RestoreEngine(
    private val database: PtgDatabase,
    private val repository: BackupRepository,
    private val gateway: TelegramGateway,
    private val vaults: VaultProvider,
    private val network: NetworkStatusProvider,
    private val media: MediaSource,
    private val exporter: MediaExporter,
    private val locationStripper: LocationStripper,
    private val settings: SettingsStore,
    private val leases: NetworkLeases,
    /** App-private root for downloads and exports in progress; excluded from backup. */
    private val directory: File,
    /** App-private cache for decrypted previews, which expire after a day. */
    private val previewDirectory: File,
    private val io: CoroutineDispatcher,
    private val clock: () -> Long,
    private val usableSpace: (File) -> Long = { it.usableSpace },
) {
    /** One at a time per item, so opening one isn't blocked behind a large batch. */
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val running = ConcurrentHashMap<String, Job>()
    private val userCancelled: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val downloadDirectory get() = File(directory, "download")
    private val exportDirectory get() = File(directory, "export")
    private val temporaryDirectory get() = File(previewDirectory, "temporary")

    private fun lockFor(objectId: String) = locks.getOrPut(objectId) { Mutex() }

    private fun isBusy(objectId: String) = locks[objectId]?.isLocked == true

    suspend fun enqueue(objectIds: List<String>) {
        for (id in objectIds) {
            val existing = database.restore().get(id)
            if (existing != null && hasPreview(existing)) continue
            database.restore().upsert(newJob(id))
        }
    }

    /** "Restore to device": download if needed, then export to the gallery. Only on request. */
    suspend fun enqueueExport(objectIds: List<String>, removeLocation: Boolean, policy: DuplicatePolicy) {
        for (id in objectIds) {
            val existing = database.restore().get(id)?.takeIf(::hasPreview)
            val job = existing?.copy(status = RestoreStatus.READY, updatedAtMs = clock()) ?: newJob(id)
            database.restore().upsert(job.copy(exportPolicy = policy.name, removeLocation = removeLocation, errorCode = null))
        }
    }

    private fun newJob(objectId: String): RestoreJobEntity {
        val now = clock()
        return RestoreJobEntity(objectId, RestoreStatus.QUEUED, createdAtMs = now, updatedAtMs = now)
    }

    private fun hasPreview(job: RestoreJobEntity) = job.previewPath?.let { File(it).isFile } == true

    /**
     * Downloads every queued item, then exports those the user asked to restore to the device.
     *
     * @return the number of objects now ready to view.
     */
    suspend fun runPending(allowMobile: Boolean, onProgress: suspend (Int, Int) -> Unit = { _, _ -> }): Int {
        var ready = 0
        val jobs = database.restore().unfinished()
        jobs.forEachIndexed { index, job ->
            onProgress(index, jobs.size)
            if (restore(job.objectId, allowMobile) is Outcome.Success) ready++
        }
        for (job in database.restore().awaitingExport()) {
            currentCoroutineContext().ensureActive()
            val policy = runCatching { DuplicatePolicy.valueOf(job.exportPolicy.orEmpty()) }.getOrDefault(DuplicatePolicy.SKIP)
            val result = export(job.objectId, job.removeLocation, policy)
            if (result is ExportResult.Failed) {
                database.restore().get(job.objectId)?.let {
                    database.restore().upsert(it.copy(exportPolicy = null, errorCode = result.error.code, updatedAtMs = clock()))
                }
            }
        }
        return ready
    }

    suspend fun restore(objectId: String, allowMobile: Boolean): Outcome<File> = lockFor(objectId).withLock {
        leases.hold(allowMobile) {
            // A child job, so cancelling this item leaves a batch it belongs to running.
            coroutineScope {
                val work = async(io) { restoreLocked(objectId, allowMobile) }
                running[objectId] = work
                try {
                    work.await()
                } catch (e: CancellationException) {
                    if (!userCancelled.remove(objectId)) throw e
                    database.restore().delete(objectId)
                    Outcome.Failure(AppError.Unexpected(CANCELLED))
                } finally {
                    running.remove(objectId)
                    userCancelled.remove(objectId)
                }
            }
        }
    }

    /**
     * The user cancelled this item: stops its download or decryption, deletes the unfinished
     * files and forgets the job, so nothing resumes it later.
     */
    suspend fun cancelAndDiscard(objectId: String) {
        val work = running[objectId]
        if (work != null) {
            userCancelled += objectId
            work.cancel()
        }
        lockFor(objectId).withLock {
            withContext(io) {
                val job = database.restore().get(objectId)
                job?.previewPath?.let { File(it).delete() }
                database.restore().delete(objectId)
                File(downloadDirectory, objectId).deleteRecursively()
                deleteIdle(previewDirectory, ignoreBusy = objectId) { it.name.substringBefore('.') == objectId }
            }
        }
    }

    private suspend fun restoreLocked(objectId: String, allowMobile: Boolean): Outcome<File> {
        val existing = database.restore().get(objectId)
        existing?.previewPath?.let(::File)?.takeIf { it.isFile }?.let { return Outcome.Success(it) }
        var job = existing ?: newJob(objectId)

        suspend fun update(status: RestoreStatus, error: String? = null, preview: String? = null) {
            job = job.copy(status = status, errorCode = error, previewPath = preview, updatedAtMs = clock())
            database.restore().upsert(job)
        }

        val linked = linkedMedia(objectId)
        var succeeded = false
        try {
            val target = database.backup().getObject(objectId) ?: throw AppException(AppError.CatalogCorrupted)
            linked.filter { it.status == BackupStatus.BACKED_UP }
                .forEach { database.localMedia().setBackupState(it.mediaKey, BackupStatus.RESTORING, objectId) }
            val preview = File(previewDirectory.apply { mkdirs() }, "$objectId.${extensionFor(target)}")
            fetch(target, allowMobile, preview) { update(it) }
            update(RestoreStatus.READY, preview = preview.absolutePath)
            repository.record(EventType.RESTORE_COMPLETED, objectId, bytes = target.plaintextSize)
            succeeded = true
            return Outcome.Success(preview)
        } catch (e: CancellationException) {
            // Left queued so it resumes; verified downloads are kept, plaintext is not.
            withContext(NonCancellable) { update(RestoreStatus.QUEUED) }
            throw e
        } catch (e: AppException) {
            update(RestoreStatus.FAILED, e.error.code)
            repository.record(EventType.RESTORE_FAILED, objectId, e.error.code)
            return Outcome.Failure(e.error)
        } catch (_: IOException) {
            val size = database.backup().getObject(objectId)?.plaintextSize ?: 0
            val error = if (usableSpace(directory) < size) AppError.InsufficientStorage(size) else AppError.CorruptedData
            update(RestoreStatus.FAILED, error.code)
            repository.record(EventType.RESTORE_FAILED, objectId, error.code)
            return Outcome.Failure(error)
        } finally {
            withContext(NonCancellable) {
                linked.forEach {
                    val current = database.localMedia().get(it.mediaKey) ?: return@forEach
                    if (current.status == BackupStatus.RESTORING) {
                        val next = if (succeeded) BackupStatus.RESTORED else BackupStatus.BACKED_UP
                        database.localMedia().setBackupState(it.mediaKey, next, current.backupObjectId)
                    }
                }
            }
        }
    }

    /** Downloads, verifies and decrypts a whole backup into [output], recording what Telegram holds. */
    private suspend fun fetch(
        target: BackupObjectEntity,
        allowMobile: Boolean,
        output: File,
        onPhase: suspend (RestoreStatus) -> Unit,
    ) {
        val parts = database.backup().parts(target.objectId)
        if (parts.size != target.partCount) throw AppException(AppError.MissingChunk)
        onPhase(RestoreStatus.DOWNLOADING)
        val files = download(target, parts, allowMobile)

        onPhase(RestoreStatus.VERIFYING)
        val context = currentCoroutineContext()
        parts.zip(files).forEach { (part, file) ->
            if (part.ciphertextSha256.isNotEmpty() &&
                Hashing.sha256Hex(file) { context.ensureActive() } != part.ciphertextSha256
            ) {
                file.delete()
                repository.setRemoteAvailability(target.objectId, RemoteAvailability.CORRUPTED)
                throw AppException(AppError.CorruptedData)
            }
        }

        onPhase(RestoreStatus.DECRYPTING)
        val vault = vaults.vaultFor(target.vaultId) ?: throw AppException(AppError.VaultLocked)
        try {
            vault.use {
                ObjectDecryptor.decryptToFile(
                    files, it, target.objectId.hexToBytes(), target.plaintextSize, target.plaintextSha256, output,
                ) { context.ensureActive() }
            }
        } catch (e: AppException) {
            if (e.error == AppError.CorruptedData || e.error == AppError.MissingChunk) {
                // The bytes Telegram returned don't authenticate; they're downloaded again next time.
                File(downloadDirectory, target.objectId).deleteRecursively()
                repository.setRemoteAvailability(target.objectId, RemoteAvailability.CORRUPTED)
            }
            throw e
        }
        File(downloadDirectory, target.objectId).deleteRecursively()
        repository.setRemoteAvailability(target.objectId, RemoteAvailability.AVAILABLE)
    }

    /**
     * Runs [block] on a verified plaintext copy and removes it straight afterwards. An existing
     * preview is used as it is. Used to make thumbnails of backups made without one.
     */
    suspend fun <T> withTemporaryCopy(
        objectId: String,
        allowMobile: Boolean,
        block: suspend (File, BackupObjectEntity) -> T,
    ): T = lockFor(objectId).withLock {
        leases.hold(allowMobile) {
            withContext(io) {
                val target = database.backup().getObject(objectId) ?: throw AppException(AppError.CatalogCorrupted)
                val cached = database.restore().get(objectId)?.previewPath?.let(::File)?.takeIf { it.isFile }
                if (cached != null) return@withContext block(cached, target)
                val copy = File(temporaryDirectory.apply { mkdirs() }, "$objectId.${extensionFor(target)}")
                try {
                    fetch(target, allowMobile, copy) {}
                    block(copy, target)
                } finally {
                    copy.delete()
                    File(downloadDirectory, objectId).deleteRecursively()
                }
            }
        }
    }

    private suspend fun linkedMedia(objectId: String): List<LocalMediaEntity> = database.localMedia().linkedTo(objectId)

    private suspend fun download(target: BackupObjectEntity, parts: List<RemoteFileEntity>, allowMobile: Boolean): List<File> {
        val folder = File(downloadDirectory, target.objectId).apply { mkdirs() }
        val cipherTotal = parts.sumOf { it.ciphertextSize }
        // Room for the ciphertext still to fetch plus the decrypted copy.
        val have = folder.listFiles().orEmpty().sumOf { it.length() }
        val required = (cipherTotal - have).coerceAtLeast(0) + target.plaintextSize + HEADROOM_BYTES
        if (usableSpace(folder) < required) throw AppException(AppError.InsufficientStorage(required))

        var completed = 0L
        val context = currentCoroutineContext()
        return parts.map { part ->
            context.ensureActive()
            if (part.state == PartState.MISSING) throw AppException(AppError.RemoteMessageDeleted)
            val file = File(folder, "part_${part.partIndex}.ptg")
            val reusable = file.isFile && file.length() == part.ciphertextSize && part.ciphertextSha256.isNotEmpty() &&
                Hashing.sha256Hex(file) { context.ensureActive() } == part.ciphertextSha256
            if (!reusable) {
                file.delete()
                requireNetwork(allowMobile)?.let { throw AppException(it) }
                gateway.setNetwork(network.current().toGatewayNetwork())
                val document = gateway.getDocument(part.chatId, part.messageId).getOrThrow()
                if (document == null) {
                    markRemoteMissing(target.objectId, part.partIndex)
                    throw AppException(AppError.RemoteMessageDeleted)
                }
                if (document.sizeBytes != part.ciphertextSize) {
                    repository.setRemoteAvailability(target.objectId, RemoteAvailability.CORRUPTED)
                    throw AppException(AppError.CorruptedData)
                }
                val base = completed
                var downloaded = false
                try {
                    guardedByNetwork(allowMobile) {
                        val progress = Channel<Long>(Channel.CONFLATED)
                        coroutineScope {
                            val writer = launch {
                                for (bytes in progress) database.restore().setProgress(target.objectId, base + bytes, cipherTotal)
                            }
                            try {
                                gateway.download(document, file) { progress.trySend(it) }.getOrThrow()
                            } finally {
                                progress.close()
                                writer.join()
                            }
                        }
                    }
                    downloaded = true
                } finally {
                    // Only complete downloads are kept for resuming.
                    if (!downloaded) file.delete()
                }
            }
            completed += part.ciphertextSize
            database.restore().setProgress(target.objectId, completed, cipherTotal)
            file
        }
    }

    /** Restores follow the network settings unless the user allowed this connection for this run. */
    suspend fun requireNetwork(allowMobile: Boolean): AppError? {
        val decision = NetworkPolicyEvaluator.evaluateRestore(
            network.current(), settings.current().networkPolicy, allowedOnce = allowMobile,
        )
        return (decision as? NetworkDecision.Blocked)?.let { NetworkPolicyEvaluator.errorFor(it.reason) }
    }

    /** True when the settings rule out the current connection but the user may allow it once. */
    suspend fun mobileConfirmationNeeded(): Boolean = requireNetwork(false) != null && requireNetwork(true) == null

    private suspend fun guardedByNetwork(allowMobile: Boolean, block: suspend () -> Unit) = coroutineScope {
        val violation = CompletableDeferred<AppError>()
        val work = async { block() }
        val guard = launch {
            // A change of network or of settings can end the permission to continue.
            combine(network.changes.onStart { emit(network.current()) }, settings.settings) { _, _ -> }.collect {
                requireNetwork(allowMobile)?.let { error -> violation.complete(error) }
            }
        }
        try {
            select {
                work.onAwait {}
                violation.onAwait { error ->
                    work.cancelAndJoin()
                    throw AppException(error)
                }
            }
        } finally {
            guard.cancelAndJoin()
        }
    }

    private suspend fun markRemoteMissing(objectId: String, partIndex: Int) {
        database.backup().setPartState(objectId, partIndex, PartState.MISSING)
        repository.setRemoteAvailability(objectId, RemoteAvailability.MISSING)
    }

    private fun extensionFor(target: BackupObjectEntity): String {
        val fromName = target.metadata().displayName.substringAfterLast('.', "").lowercase()
        return fromName.takeIf { it.length in 2..5 && it.all(Char::isLetterOrDigit) }
            ?: if (target.kind == MediaKind.PHOTO) "jpg" else "mp4"
    }

    /** A file already on the device with exactly these bytes, found by size and then by hash. */
    suspend fun findIdenticalOnDevice(target: BackupObjectEntity): LocalMediaEntity? {
        val context = currentCoroutineContext()
        return database.localMedia().withSize(target.plaintextSize).firstOrNull { candidate ->
            if (candidate.availability != LocalAvailability.AVAILABLE) return@firstOrNull false
            val stamp = media.stamp(candidate.uri, candidate.origin) ?: return@firstOrNull false
            val sha = candidate.contentSha256?.takeIf { candidate.fingerprintStamp == stamp.encode() }
                ?: try {
                    media.open(candidate.uri, candidate.origin).use { opened ->
                        Hashing.fingerprint(opened.stream, Long.MAX_VALUE) { context.ensureActive() }.sha256
                    }
                } catch (_: AppException) {
                    null
                } catch (_: IOException) {
                    null
                }
            sha == target.plaintextSha256
        }
    }

    /** Copies a restored item into the public gallery. Only call after explicit confirmation. */
    suspend fun export(objectId: String, removeLocation: Boolean, policy: DuplicatePolicy): ExportResult =
        withContext(io) {
            val job = database.restore().get(objectId)
            val preview = job?.previewPath?.let(::File)?.takeIf { it.isFile }
            val target = database.backup().getObject(objectId)
            if (job == null || preview == null || target == null) return@withContext ExportResult.Failed(AppError.ExportFailed)
            val metadata = target.metadata()
            val folder = exporter.targetFolder(target.kind, metadata.relativePath)
            var replaced = 0
            var replaceImpossible = false
            var stripped: File? = null
            try {
                val identical = findIdenticalOnDevice(target)
                // Replacing identical bytes would change nothing, so REPLACE also skips here,
                // unless the user wants a copy without location.
                if (identical != null && policy != DuplicatePolicy.KEEP_BOTH && !removeLocation) {
                    database.restore().upsert(
                        job.copy(status = RestoreStatus.SKIPPED_DUPLICATE, exportPolicy = null, updatedAtMs = clock()),
                    )
                    return@withContext ExportResult.SkippedDuplicate
                }
                val outgoing = if (removeLocation) {
                    locationStripper.strip(preview, metadata.mimeType, exportDirectory).also { stripped = it }
                } else {
                    preview
                }
                if (policy == DuplicatePolicy.REPLACE) {
                    val sameName = exporter.findByName(target.kind, folder, metadata.displayName)
                    replaceImpossible = sameName.any { !it.createdByThisApp }
                    // The new copy is written first, so a failed export never loses the old one.
                    val uri = exporter.export(outgoing, target.kind, metadata, folder)
                    replaced = sameName.filter { it.createdByThisApp }.count { exporter.delete(it.uri) }
                    return@withContext finishExport(job, uri, replaced, replaceImpossible)
                }
                finishExport(job, exporter.export(outgoing, target.kind, metadata, folder), replaced, replaceImpossible)
            } catch (e: AppException) {
                ExportResult.Failed(e.error)
            } catch (_: IOException) {
                ExportResult.Failed(AppError.ExportFailed)
            } catch (_: SecurityException) {
                ExportResult.Failed(AppError.MediaPermissionRevoked)
            } finally {
                stripped?.delete()
            }
        }

    private suspend fun finishExport(job: RestoreJobEntity, uri: String, replaced: Int, impossible: Boolean): ExportResult {
        database.restore().upsert(
            job.copy(status = RestoreStatus.EXPORTED, exportedUri = uri, exportPolicy = null, errorCode = null, updatedAtMs = clock()),
        )
        repository.record(EventType.EXPORTED, job.objectId)
        return ExportResult.Exported(uri, replaced, impossible)
    }

    /** Removes every decrypted preview and cached download that isn't being written right now. */
    suspend fun clearPreviews() = withContext(io) {
        deleteIdle(previewDirectory) { true }
        deleteIdle(temporaryDirectory) { true }
        downloadDirectory.listFiles().orEmpty().filterNot { isBusy(it.name) }.forEach { it.deleteRecursively() }
        exportDirectory.deleteRecursively()
        database.restore().deleteReadyJobs()
        forgetMissingPreviews()
    }

    /**
     * Removes plaintext left by a killed process and previews older than a day.
     *
     * @return the number of files removed.
     */
    suspend fun removeStalePlaintext(): Int = withContext(io) {
        exportDirectory.deleteRecursively()
        // 1.0.0 kept previews here; they now live in the cache.
        val legacy = File(directory, "preview")
        var removed = legacy.walkTopDown().count { it.isFile }
        legacy.deleteRecursively()
        removed += deleteIdle(temporaryDirectory) { true }
        val waiting = database.restore().awaitingExport().mapTo(HashSet()) { it.objectId }
        val oldest = clock() - PREVIEW_LIFETIME_MS
        removed += deleteIdle(previewDirectory) { file ->
            file.name.endsWith(".partial") ||
                (file.lastModified() < oldest && file.name.substringBefore('.') !in waiting)
        }
        forgetMissingPreviews()
        removed
    }

    private fun deleteIdle(folder: File, ignoreBusy: String? = null, matches: (File) -> Boolean): Int =
        folder.listFiles().orEmpty()
            .filter { file ->
                val owner = file.name.substringBefore('.')
                file.isFile && (owner == ignoreBusy || !isBusy(owner)) && matches(file)
            }
            .count { it.delete() }

    /** Jobs whose cached file is gone (cleared, expired or evicted by Android) lose the reference. */
    private suspend fun forgetMissingPreviews() {
        database.restore().withPreviews()
            .filter { job -> !hasPreview(job) && !isBusy(job.objectId) }
            .forEach { job ->
                // A pending "Restore to device" downloads it again.
                val status = if (job.exportPolicy != null && job.status == RestoreStatus.READY) RestoreStatus.QUEUED else job.status
                database.restore().upsert(job.copy(previewPath = null, status = status))
            }
    }

    companion object {
        private const val HEADROOM_BYTES = 64L * 1024 * 1024
        private const val PREVIEW_LIFETIME_MS = 24 * 60 * 60 * 1000L

        /** The outcome of an item the user cancelled; never shown as a failure. */
        const val CANCELLED = "cancelled"
    }
}
