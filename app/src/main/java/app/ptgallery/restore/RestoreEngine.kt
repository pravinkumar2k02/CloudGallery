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
import app.ptgallery.common.telegram.TelegramGateway
import app.ptgallery.crypto.ObjectDecryptor
import app.ptgallery.data.db.Availability
import app.ptgallery.data.db.BackupObjectEntity
import app.ptgallery.data.db.EventType
import app.ptgallery.data.db.LocalMediaEntity
import app.ptgallery.data.db.ObjectState
import app.ptgallery.data.db.PartState
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.db.RemoteFileEntity
import app.ptgallery.data.db.RestoreJobEntity
import app.ptgallery.data.db.RestoreStatus
import app.ptgallery.data.media.MediaSource
import app.ptgallery.data.network.NetworkStatusProvider
import app.ptgallery.data.network.toGatewayNetwork
import app.ptgallery.data.security.VaultProvider
import app.ptgallery.data.settings.DuplicatePolicy
import app.ptgallery.data.settings.SettingsStore
import java.io.File
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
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
 * Download, verify, decrypt into private storage, and (only when asked) export.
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
    /** App-private root for downloads and decrypted previews; excluded from backup. */
    private val directory: File,
    private val io: CoroutineDispatcher,
    private val clock: () -> Long,
    private val usableSpace: (File) -> Long = { it.usableSpace },
) {
    private val mutex = Mutex()
    private val previewDirectory get() = File(directory, "preview")
    private val downloadDirectory get() = File(directory, "download")

    suspend fun enqueue(objectIds: List<String>) {
        val now = clock()
        for (id in objectIds) {
            val existing = database.restore().get(id)
            if (existing?.status == RestoreStatus.READY && existing.previewPath?.let { File(it).isFile } == true) continue
            database.restore().upsert(RestoreJobEntity(id, RestoreStatus.QUEUED, createdAtMs = now, updatedAtMs = now))
        }
    }

    /** @return the number of objects now ready to preview. */
    suspend fun runPending(allowMobile: Boolean, onProgress: suspend (Int, Int) -> Unit = { _, _ -> }): Int {
        var ready = 0
        val jobs = database.restore().unfinished()
        jobs.forEachIndexed { index, job ->
            onProgress(index, jobs.size)
            if (restore(job.objectId, allowMobile) is Outcome.Success) ready++
        }
        return ready
    }

    suspend fun restore(objectId: String, allowMobile: Boolean): Outcome<File> = mutex.withLock {
        withContext(io) { restoreLocked(objectId, allowMobile) }
    }

    private suspend fun restoreLocked(objectId: String, allowMobile: Boolean): Outcome<File> {
        val existing = database.restore().get(objectId)
        existing?.previewPath?.let(::File)?.takeIf { it.isFile }?.let { return Outcome.Success(it) }
        var job = existing ?: RestoreJobEntity(objectId, RestoreStatus.QUEUED, createdAtMs = clock(), updatedAtMs = clock())

        suspend fun update(status: RestoreStatus, error: String? = null, preview: String? = null) {
            job = job.copy(status = status, errorCode = error, previewPath = preview, updatedAtMs = clock())
            database.restore().upsert(job)
        }

        val linked = linkedMedia(objectId)
        var succeeded = false
        try {
            val target = database.backup().getObject(objectId) ?: throw AppException(AppError.CatalogCorrupted)
            val parts = database.backup().parts(objectId)
            if (parts.size != target.partCount) throw AppException(AppError.MissingChunk)
            linked.filter { it.status == BackupStatus.BACKED_UP }
                .forEach { database.localMedia().setBackupState(it.mediaKey, BackupStatus.RESTORING, objectId) }

            update(RestoreStatus.DOWNLOADING)
            val files = download(target, parts, allowMobile)

            update(RestoreStatus.VERIFYING)
            val context = currentCoroutineContext()
            parts.zip(files).forEach { (part, file) ->
                if (part.ciphertextSha256.isNotEmpty() &&
                    Hashing.sha256Hex(file) { context.ensureActive() } != part.ciphertextSha256
                ) {
                    file.delete()
                    throw AppException(AppError.CorruptedData)
                }
            }

            update(RestoreStatus.DECRYPTING)
            val vault = vaults.vaultFor(target.vaultId) ?: throw AppException(AppError.VaultLocked)
            previewDirectory.mkdirs()
            val preview = File(previewDirectory, "$objectId.${extensionFor(target)}")
            vault.use {
                ObjectDecryptor.decryptToFile(
                    files, it, objectId.hexToBytes(), target.plaintextSize, target.plaintextSha256, preview,
                ) { context.ensureActive() }
            }
            File(downloadDirectory, objectId).deleteRecursively()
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

    private suspend fun linkedMedia(objectId: String): List<LocalMediaEntity> =
        database.localMedia().snapshot().filter { it.backupObjectId == objectId }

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
                if (document.sizeBytes != part.ciphertextSize) throw AppException(AppError.CorruptedData)
                val base = completed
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
        database.backup().setObjectState(objectId, ObjectState.REMOTE_MISSING, null)
        linkedMedia(objectId).forEach {
            database.localMedia().setBackupState(it.mediaKey, BackupStatus.REMOTE_DELETED, null)
        }
        repository.record(EventType.REMOTE_MISSING, objectId)
    }

    private fun extensionFor(target: BackupObjectEntity): String {
        val fromName = target.metadata().displayName.substringAfterLast('.', "").lowercase()
        return fromName.takeIf { it.length in 2..5 && it.all(Char::isLetterOrDigit) }
            ?: if (target.kind == app.ptgallery.common.model.MediaKind.PHOTO) "jpg" else "mp4"
    }

    /** A file already on the device with exactly these bytes, found by size and then by hash. */
    suspend fun findIdenticalOnDevice(target: BackupObjectEntity): LocalMediaEntity? {
        val context = currentCoroutineContext()
        return database.localMedia().withSize(target.plaintextSize).firstOrNull { candidate ->
            if (candidate.availability != Availability.AVAILABLE) return@firstOrNull false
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
                    database.restore().upsert(job.copy(status = RestoreStatus.SKIPPED_DUPLICATE, updatedAtMs = clock()))
                    return@withContext ExportResult.SkippedDuplicate
                }
                val outgoing = if (removeLocation) {
                    locationStripper.strip(preview, metadata.mimeType, File(directory, "export")).also { stripped = it }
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
        database.restore().upsert(job.copy(status = RestoreStatus.EXPORTED, exportedUri = uri, updatedAtMs = clock()))
        repository.record(EventType.EXPORTED, job.objectId)
        return ExportResult.Exported(uri, replaced, impossible)
    }

    /** Removes every decrypted preview and cached download. */
    suspend fun clearPreviews() = mutex.withLock {
        withContext(io) {
            previewDirectory.deleteRecursively()
            downloadDirectory.deleteRecursively()
            File(directory, "export").deleteRecursively()
            database.restore().deleteReadyJobs()
        }
    }

    /** Removes plaintext that a killed process may have left half-written. */
    suspend fun removeStalePlaintext(): Int = mutex.withLock {
        withContext(io) {
            File(directory, "export").deleteRecursively()
            ObjectDecryptor.deleteStalePartials(previewDirectory)
        }
    }

    private companion object {
        const val HEADROOM_BYTES = 64L * 1024 * 1024
    }
}
