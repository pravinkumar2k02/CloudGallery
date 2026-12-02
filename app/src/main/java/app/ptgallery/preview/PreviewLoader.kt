package app.ptgallery.preview

import app.ptgallery.backup.BackupRepository
import app.ptgallery.common.error.AppError
import app.ptgallery.common.backup.Transport
import app.ptgallery.common.error.AppException
import app.ptgallery.common.io.toHex
import app.ptgallery.common.model.LocalAvailability
import app.ptgallery.common.model.MediaKind
import app.ptgallery.common.model.RemoteAvailability
import app.ptgallery.common.telegram.TelegramGateway
import app.ptgallery.core.SafeLog
import app.ptgallery.data.db.BackupObjectEntity
import app.ptgallery.data.db.PartState
import app.ptgallery.data.db.PreviewJobEntity
import app.ptgallery.data.db.PreviewStatus
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.network.NetworkLeases
import app.ptgallery.data.network.NetworkStatusProvider
import app.ptgallery.data.network.toGatewayNetwork
import app.ptgallery.restore.RemoteCatalogService
import app.ptgallery.restore.RestoreEngine
import app.ptgallery.restore.VaultCache
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Thumbnails for backups. While the original is still on the phone, one is made from it. For a
 * backup without a copy here, the encrypted thumbnail at the start of the first part is enough
 * for newer backups. Older ones can only be previewed from the whole file, which happens
 * automatically only for small photos on screen, and otherwise when asked; the temporary
 * decrypted file is removed straight away. Everything stored stays app-private.
 */
class PreviewLoader(
    private val database: PtgDatabase,
    private val repository: BackupRepository,
    private val gateway: TelegramGateway,
    private val catalogs: RemoteCatalogService,
    private val restore: RestoreEngine,
    private val network: NetworkStatusProvider,
    private val leases: NetworkLeases,
    private val thumbnails: ThumbnailStore,
    private val maker: ThumbnailMaker,
    private val clock: () -> Long,
) {
    /** One run through the queue at a time; within it several previews load side by side. */
    private val draining = Mutex()
    private val keeping = Mutex()
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val discarded: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val retriedFailures: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Files that gave no thumbnail, so they aren't decoded again and again. */
    private val unreadable: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Telegram asked for a pause until then. */
    @Volatile private var pausedUntilMs = 0L

    fun cached(objectId: String): File? = thumbnails.get(objectId)

    /**
     * Queues a thumbnail for an item on screen, ahead of those queued earlier. Settled failures
     * are retried only when the user asks, or with [retryFailureOnce] once per app run.
     *
     * @return true if there's work for the preview worker.
     */
    suspend fun request(objectId: String, retryFailureOnce: Boolean = false): Boolean {
        if (thumbnails.get(objectId) != null) return false
        val job = database.previews().get(objectId)
        return when (job?.status) {
            null, PreviewStatus.READY -> {
                queue(objectId)
                true
            }

            PreviewStatus.QUEUED, PreviewStatus.WAITING_NETWORK -> {
                database.previews().upsert(job.copy(errorCode = null, updatedAtMs = clock()))
                true
            }

            PreviewStatus.FAILED -> (retryFailureOnce && retriedFailures.add(objectId)).also { if (it) queue(objectId) }
            // Only the start of the file was looked at; now that it's on screen, more is allowed.
            PreviewStatus.NEEDS_DOWNLOAD -> (job.errorCode == HEADER_ONLY).also { if (it) queue(objectId) }
            else -> false
        }
    }

    private suspend fun queue(objectId: String) {
        database.previews().upsert(PreviewJobEntity(objectId, PreviewStatus.QUEUED, updatedAtMs = clock()))
    }

    /**
     * A cached thumbnail that doesn't display is removed and fetched again; if the new one
     * doesn't display either, it waits for the user to retry.
     */
    suspend fun discard(objectId: String) {
        thumbnails.delete(objectId)
        if (discarded.add(objectId)) {
            database.previews().delete(objectId)
        } else {
            database.previews().upsert(PreviewJobEntity(objectId, PreviewStatus.FAILED, updatedAtMs = clock()))
        }
    }

    /** The user asked to try again, which also allows downloading a whole file. */
    suspend fun retry(objectId: String) {
        database.previews().upsert(
            PreviewJobEntity(objectId, PreviewStatus.QUEUED, explicit = true, updatedAtMs = clock()),
        )
    }

    /**
     * Queues thumbnails before they're scrolled to, behind anything on screen. Only the start of a
     * file is ever fetched this way, never the whole one.
     *
     * @param soon fetched on any connection the settings allow, in this order.
     * @param later the rest of the library, fetched only on unmetered Wi-Fi.
     * @return true if there's work for the preview worker.
     */
    suspend fun prefetch(soon: List<String>, later: List<String> = emptyList()): Boolean {
        val wanted = soon.map { it to AHEAD } + if (unmetered()) later.map { it to LIBRARY } else emptyList()
        if (wanted.isEmpty()) return false
        val queued = database.previews().objectIds().toHashSet()
        val stored = thumbnails.present()
        val jobs = wanted.mapIndexedNotNull { index, (objectId, note) ->
            if (objectId in queued || objectId in stored) {
                null
            } else {
                // Ages below any request made for a visible item.
                PreviewJobEntity(objectId, PreviewStatus.QUEUED, errorCode = note, updatedAtMs = (wanted.size - index).toLong())
            }
        }
        if (jobs.isNotEmpty()) database.previews().insertAllIfAbsent(jobs)
        return jobs.isNotEmpty() || database.previews().pendingCount() > 0
    }

    private fun unmetered(): Boolean = network.current().let {
        (it.transport == Transport.WIFI || it.transport == Transport.ETHERNET) && !it.metered
    }

    /**
     * Makes thumbnails of backups whose original is still on this phone, from that file, so that
     * deleting it later shows its backup at once. Uses no network.
     *
     * @return the number made.
     */
    suspend fun keepFromDevice(): Int {
        if (!keeping.tryLock()) return 0
        try {
            val stored = thumbnails.present()
            val missing = database.backup().completeObjects()
                .filter { it.objectId !in stored && it.objectId !in unreadable }
            if (missing.isEmpty()) return 0
            val here = database.localMedia().snapshot().filter { it.availability == LocalAvailability.AVAILABLE }
            val linked = here.filter { it.backupObjectId != null && it.status.hasRemoteCopy }.associateBy { it.backupObjectId }
            val identical = here.filter { it.contentSha256 != null }.associateBy { it.contentSha256 to it.sizeBytes }
            var made = 0
            for (backup in missing) {
                currentCoroutineContext().ensureActive()
                val file = identical[backup.plaintextSha256 to backup.plaintextSize] ?: linked[backup.objectId] ?: continue
                val thumbnail = maker.fromMedia(file.uri, file.kind, file.mimeType)
                if (thumbnail != null && thumbnails.put(backup.objectId, thumbnail.jpeg) != null) {
                    made++
                } else {
                    unreadable += backup.objectId
                }
            }
            return made
        } finally {
            keeping.unlock()
        }
    }

    /** Keeps a thumbnail made from an original the user has just opened, if there was none. */
    suspend fun adopt(objectId: String) {
        if (thumbnails.get(objectId) != null) return
        val copy = database.restore().get(objectId)?.previewPath?.let(::File)?.takeIf { it.isFile } ?: return
        val kind = database.backup().getObject(objectId)?.kind ?: return
        val thumbnail = maker.fromFile(copy, kind) ?: return
        if (thumbnails.put(objectId, thumbnail.jpeg) != null) {
            database.previews().upsert(PreviewJobEntity(objectId, PreviewStatus.READY, updatedAtMs = clock()))
        }
    }

    /**
     * Works through the queue, several at a time, taking whatever was asked for most recently.
     *
     * @return false if the network or Telegram stopped the work, so it should be tried again later.
     */
    suspend fun processPending(): Boolean = draining.withLock {
        if (clock() < pausedUntilMs) return@withLock false
        database.previews().requeueInterrupted()
        val claimed: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val stopped = AtomicBoolean(false)
        VaultCache().use { vaults ->
            coroutineScope {
                val free = Semaphore(PARALLEL)
                while (true) {
                    free.acquire()
                    val job = if (stopped.get()) {
                        null
                    } else {
                        database.previews().pending(claimed.size + 1).firstOrNull { it.objectId !in claimed }
                    }
                    if (job == null) {
                        free.release()
                        if (claimed.isEmpty() || stopped.get()) break
                        // Others are still loading, and more may be asked for meanwhile.
                        delay(IDLE_POLL_MS)
                        continue
                    }
                    if (job.errorCode == LIBRARY && !unmetered()) {
                        // Left for the next time there's unmetered Wi-Fi.
                        database.previews().delete(job.objectId)
                        free.release()
                        continue
                    }
                    claimed += job.objectId
                    launch {
                        try {
                            val ahead = job.errorCode == AHEAD || job.errorCode == LIBRARY
                            val status = load(job.objectId, job.explicit, false, !ahead, vaults)
                            if (status == PreviewStatus.WAITING_NETWORK || status == PreviewStatus.QUEUED) stopped.set(true)
                        } finally {
                            claimed -= job.objectId
                            free.release()
                        }
                    }
                }
            }
        }
        if (stopped.get()) database.previews().markQueuedWaiting()
        !stopped.get()
    }

    suspend fun load(
        objectId: String,
        explicit: Boolean = false,
        allowOnce: Boolean = false,
        allowFullDownload: Boolean = true,
    ): PreviewStatus = VaultCache().use { load(objectId, explicit, allowOnce, allowFullDownload, it) }

    private suspend fun load(
        objectId: String,
        explicit: Boolean,
        allowOnce: Boolean,
        allowFullDownload: Boolean,
        vaults: VaultCache,
    ): PreviewStatus = locks.getOrPut(objectId) { Mutex() }.withLock {
        loadLocked(objectId, explicit, allowOnce, allowFullDownload, vaults)
    }

    private suspend fun loadLocked(
        objectId: String,
        explicit: Boolean,
        allowOnce: Boolean,
        allowFullDownload: Boolean,
        vaults: VaultCache,
    ): PreviewStatus {
        var attempts = database.previews().get(objectId)?.attempts ?: 0
        suspend fun settle(status: PreviewStatus, error: AppError? = null): PreviewStatus {
            database.previews().upsert(PreviewJobEntity(objectId, status, error?.code, explicit, attempts, clock()))
            return status
        }
        if (thumbnails.get(objectId) != null) return settle(PreviewStatus.READY)
        val target = database.backup().getObject(objectId)
        if (target == null) {
            database.previews().delete(objectId)
            return PreviewStatus.UNAVAILABLE
        }
        if (target.remoteAvailability == RemoteAvailability.MISSING) {
            return settle(PreviewStatus.UNAVAILABLE, AppError.RemoteMessageDeleted)
        }
        if (target.remoteAvailability == RemoteAvailability.CORRUPTED) {
            return settle(PreviewStatus.CORRUPTED, AppError.CorruptedData)
        }
        restore.requireNetwork(allowOnce)?.let { return settle(PreviewStatus.WAITING_NETWORK, it) }
        attempts++
        return try {
            val status = leases.hold(allowOnce) { fetch(target, explicit, allowOnce, allowFullDownload, vaults, ::settle) }
            if (status == PreviewStatus.NEEDS_DOWNLOAD && !allowFullDownload) {
                database.previews().get(objectId)?.let { database.previews().upsert(it.copy(errorCode = HEADER_ONLY)) }
            }
            status
        } catch (e: CancellationException) {
            withContext(NonCancellable) { settle(PreviewStatus.QUEUED) }
            throw e
        } catch (e: AppException) {
            if (e.error == AppError.CorruptedData) {
                repository.setRemoteAvailability(objectId, RemoteAvailability.CORRUPTED)
            }
            (e.error as? AppError.FloodWait)?.let { pausedUntilMs = clock() + it.seconds * 1000L }
            settle(statusFor(e.error), e.error)
        } catch (_: IOException) {
            settle(PreviewStatus.FAILED, AppError.Unexpected("preview_io"))
        } catch (e: RuntimeException) {
            // One bad item mustn't stop the others loading beside it.
            SafeLog.warn("A preview failed", e)
            settle(PreviewStatus.FAILED, AppError.Unexpected("preview"))
        }
    }

    private suspend fun fetch(
        target: BackupObjectEntity,
        explicit: Boolean,
        allowOnce: Boolean,
        allowFullDownload: Boolean,
        vaults: VaultCache,
        settle: suspend (PreviewStatus, AppError?) -> PreviewStatus,
    ): PreviewStatus {
        val objectId = target.objectId
        settle(PreviewStatus.DOWNLOADING, null)
        gateway.setNetwork(network.current().toGatewayNetwork())
        val first = database.backup().parts(objectId).firstOrNull { it.partIndex == 0 }
        if (first == null || first.state == PartState.MISSING) {
            return settle(PreviewStatus.UNAVAILABLE, AppError.RemoteMessageDeleted)
        }
        val document = gateway.getDocument(first.chatId, first.messageId).getOrThrow()
        if (document == null) {
            database.backup().setPartState(objectId, 0, PartState.MISSING)
            repository.setRemoteAvailability(objectId, RemoteAvailability.MISSING)
            return settle(PreviewStatus.UNAVAILABLE, AppError.RemoteMessageDeleted)
        }
        val description = catalogs.describePart(document, { settle(PreviewStatus.DECRYPTING, null) }) { header ->
            catalogs.vaultFor(header, null, vaults)
        }
        if (description.header.objectId.toHex() != objectId) throw AppException(AppError.CorruptedData)
        val embedded = description.backup.preview?.decode()
        if (embedded != null) {
            return if (thumbnails.put(objectId, embedded) != null) {
                settle(PreviewStatus.READY, null)
            } else {
                settle(PreviewStatus.FAILED, AppError.Unexpected("preview_cache"))
            }
        }
        // Made before thumbnails were embedded: only the whole file can produce one.
        val smallPhoto = target.kind == MediaKind.PHOTO && target.plaintextSize <= AUTOMATIC_FULL_DOWNLOAD_BYTES
        if (!allowFullDownload || !(explicit || smallPhoto)) return settle(PreviewStatus.NEEDS_DOWNLOAD, null)
        settle(PreviewStatus.DOWNLOADING, null)
        val thumbnail = restore.withTemporaryCopy(objectId, allowOnce) { file, stored ->
            settle(PreviewStatus.DECRYPTING, null)
            maker.fromFile(file, stored.kind)
        }
        return if (thumbnail != null && thumbnails.put(objectId, thumbnail.jpeg) != null) {
            settle(PreviewStatus.READY, null)
        } else {
            settle(PreviewStatus.FAILED, AppError.Unexpected("preview_decode"))
        }
    }

    private fun statusFor(error: AppError) = when (error) {
        AppError.VaultLocked, AppError.WrongRecoverySecret -> PreviewStatus.WRONG_KEY
        AppError.CorruptedData, AppError.CatalogCorrupted, AppError.MissingChunk, is AppError.UnsupportedFormat ->
            PreviewStatus.CORRUPTED

        AppError.RemoteMessageDeleted -> PreviewStatus.UNAVAILABLE
        is AppError.FloodWait -> PreviewStatus.QUEUED
        AppError.NoInternet, AppError.WifiRequired, AppError.MobileDataProhibited, AppError.RoamingProhibited ->
            PreviewStatus.WAITING_NETWORK

        else -> PreviewStatus.FAILED
    }

    companion object {
        /** How many previews load side by side. */
        const val PARALLEL = 4
        private const val IDLE_POLL_MS = 40L

        // Notes kept on a job, in the field otherwise used for errors.
        private const val AHEAD = "ahead"
        private const val LIBRARY = "library"
        private const val HEADER_ONLY = "header_only"

        /** Older backups: photos up to this size are previewed without being asked. */
        const val AUTOMATIC_FULL_DOWNLOAD_BYTES = 5L * 1024 * 1024
    }
}
