package app.ptgallery.preview

import app.ptgallery.backup.BackupRepository
import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.common.io.toHex
import app.ptgallery.common.model.MediaKind
import app.ptgallery.common.model.RemoteAvailability
import app.ptgallery.common.telegram.TelegramGateway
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
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Thumbnails for backups without a copy on this phone. The encrypted thumbnail at the start of
 * the first part is enough for newer backups. Older ones can only be previewed from the whole
 * file, which happens automatically only for small photos on screen, and otherwise when asked;
 * the temporary decrypted file is removed straight away. Everything cached stays app-private.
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
    private val mutex = Mutex()
    private val discarded: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val retriedFailures: MutableSet<String> = ConcurrentHashMap.newKeySet()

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
                database.previews().upsert(job.copy(updatedAtMs = clock()))
                true
            }

            PreviewStatus.FAILED -> (retryFailureOnce && retriedFailures.add(objectId)).also { if (it) queue(objectId) }
            else -> false
        }
    }

    private suspend fun queue(objectId: String) {
        database.previews().upsert(PreviewJobEntity(objectId, PreviewStatus.QUEUED, updatedAtMs = clock()))
    }

    /**
     * Queues thumbnails that will probably be scrolled to, behind anything on screen.
     *
     * @param objectIds in the order they should be fetched.
     * @return true if anything was added.
     */
    suspend fun prefetch(objectIds: List<String>): Boolean {
        var added = false
        objectIds.forEachIndexed { index, objectId ->
            if (thumbnails.get(objectId) == null && database.previews().get(objectId) == null) {
                // Ages below any request made for a visible item.
                database.previews().insertIfAbsent(
                    PreviewJobEntity(objectId, PreviewStatus.QUEUED, updatedAtMs = (objectIds.size - index).toLong()),
                )
                added = true
            }
        }
        return added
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

    /** @return false if the network stopped the work, so it should be tried again later. */
    suspend fun processPending(): Boolean {
        database.previews().requeueInterrupted()
        while (true) {
            val job = database.previews().pending(1).firstOrNull() ?: return true
            if (load(job.objectId, job.explicit) == PreviewStatus.WAITING_NETWORK) {
                database.previews().markQueuedWaiting()
                return false
            }
        }
    }

    suspend fun load(
        objectId: String,
        explicit: Boolean = false,
        allowOnce: Boolean = false,
        allowFullDownload: Boolean = true,
    ): PreviewStatus = mutex.withLock { loadLocked(objectId, explicit, allowOnce, allowFullDownload) }

    private suspend fun loadLocked(
        objectId: String,
        explicit: Boolean,
        allowOnce: Boolean,
        allowFullDownload: Boolean,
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
            leases.hold(allowOnce) { fetch(target, explicit, allowOnce, allowFullDownload, ::settle) }
        } catch (e: CancellationException) {
            withContext(NonCancellable) { settle(PreviewStatus.QUEUED) }
            throw e
        } catch (e: AppException) {
            if (e.error == AppError.CorruptedData) {
                repository.setRemoteAvailability(objectId, RemoteAvailability.CORRUPTED)
            }
            settle(statusFor(e.error), e.error)
        } catch (_: IOException) {
            settle(PreviewStatus.FAILED, AppError.Unexpected("preview_io"))
        }
    }

    private suspend fun fetch(
        target: BackupObjectEntity,
        explicit: Boolean,
        allowOnce: Boolean,
        allowFullDownload: Boolean,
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
        val description = VaultCache().use { cache ->
            catalogs.describePart(document, { settle(PreviewStatus.DECRYPTING, null) }) { header ->
                catalogs.vaultFor(header, null, cache)
            }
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
        AppError.NoInternet, AppError.WifiRequired, AppError.MobileDataProhibited, AppError.RoamingProhibited ->
            PreviewStatus.WAITING_NETWORK

        else -> PreviewStatus.FAILED
    }

    companion object {
        /** Older backups: photos up to this size are previewed without being asked. */
        const val AUTOMATIC_FULL_DOWNLOAD_BYTES = 5L * 1024 * 1024
    }
}
