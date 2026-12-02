package app.ptgallery.ui.restore

import app.ptgallery.backup.metadata
import app.ptgallery.common.model.LocalAvailability
import app.ptgallery.common.model.MediaKind
import app.ptgallery.common.model.RemoteAvailability
import app.ptgallery.crypto.RecoveryKey
import app.ptgallery.crypto.RecoverySecret
import app.ptgallery.data.db.BackupObjectEntity
import app.ptgallery.data.db.LocalMediaEntity
import app.ptgallery.data.db.PreviewJobEntity
import app.ptgallery.data.db.PreviewStatus
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.db.RestoreJobEntity
import app.ptgallery.data.db.RestoreStatus
import app.ptgallery.preview.ThumbnailStore
import app.ptgallery.ui.common.ErrorText
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn

/**
 * One backed-up item as the backup screens show it. The device side and the Telegram side are
 * independent: deleting a file from the phone never hides or breaks its backup.
 */
data class BackupItem(
    val objectId: String,
    val kind: MediaKind,
    val name: String,
    val takenAtMs: Long,
    val sizeBytes: Long,
    val albumName: String,
    val local: LocalAvailability,
    val remote: RemoteAvailability,
    /** A file on this phone with exactly the backed-up content. */
    val localUri: String?,
    val job: RestoreJobEntity?,
    val preview: PreviewStatus?,
    /** The cached encrypted-backup thumbnail, decrypted into private cache. */
    val thumbnail: File?,
) {
    /** A verified, decrypted copy is ready in private storage. */
    val isDownloaded: Boolean get() = job?.previewPath != null && job.status in DOWNLOADED

    val isDeletedFromDevice: Boolean get() = localUri == null && local == LocalAvailability.DELETED

    /** Viewing it in full means fetching it from Telegram first. */
    val needsDownload: Boolean get() = localUri == null && !isDownloaded && remote.isUsable

    private companion object {
        val DOWNLOADED = setOf(RestoreStatus.READY, RestoreStatus.EXPORTED, RestoreStatus.SKIPPED_DUPLICATE)
    }
}

fun downloadPercent(job: RestoreJobEntity): Int? =
    if (job.bytesTotal > 0) (job.bytesDone * 100 / job.bytesTotal).toInt().coerceIn(0, 100) else null

/** The short status under a backed-up item. */
fun backupStatusText(item: BackupItem): String = when (item.remote) {
    RemoteAvailability.MISSING ->
        if (item.localUri != null) "Remote file unavailable · still on this device" else "Remote file unavailable"

    RemoteAvailability.CORRUPTED ->
        if (item.localUri != null) "Corrupted backup · still on this device" else "Corrupted backup"

    RemoteAvailability.AVAILABLE, RemoteAvailability.UNKNOWN -> jobText(item.job) ?: when {
        item.localUri != null -> "Backed up · On this device"
        item.local == LocalAvailability.DELETED -> "Backed up · Deleted from device"
        item.local == LocalAvailability.PERMISSION_LOST -> "Backed up · No access to the device copy"
        else -> "In backup"
    }
}

fun jobText(job: RestoreJobEntity?): String? = when (job?.status) {
    null -> null
    RestoreStatus.QUEUED -> "Queued"
    RestoreStatus.DOWNLOADING -> "Downloading" + (downloadPercent(job)?.let { " $it%" } ?: "")
    RestoreStatus.VERIFYING -> "Verifying"
    RestoreStatus.DECRYPTING -> "Decrypting"
    RestoreStatus.READY -> when {
        job.errorCode != null -> "Restore failed: " + (ErrorText.message(job.errorCode) ?: "try again")
        job.previewPath != null -> "Ready to view"
        else -> null
    }

    RestoreStatus.EXPORTED -> "Restored to this device"
    RestoreStatus.SKIPPED_DUPLICATE -> "Already on device"
    RestoreStatus.FAILED -> "Retry required: " + (ErrorText.message(job.errorCode) ?: "download failed")
}

/** What a preview without a picture is doing, or why there is none. */
fun previewStatusText(status: PreviewStatus?): String = when (status) {
    null, PreviewStatus.QUEUED, PreviewStatus.DOWNLOADING -> "Downloading encrypted preview"
    PreviewStatus.DECRYPTING -> "Decrypting preview"
    PreviewStatus.READY -> "Ready"
    PreviewStatus.UNAVAILABLE -> "Remote file unavailable"
    PreviewStatus.WRONG_KEY -> "Wrong recovery key"
    PreviewStatus.CORRUPTED -> "Corrupted backup"
    PreviewStatus.NEEDS_DOWNLOAD -> "No small preview stored"
    PreviewStatus.WAITING_NETWORK -> "Waiting for network"
    PreviewStatus.FAILED -> "Retry required"
}

/** One field accepts either secret; the recovery key's checksum identifies it. */
fun recoverySecretOf(text: String): RecoverySecret? =
    if (text.isEmpty()) null else RecoveryKey.parse(text)?.let(RecoverySecret::Key) ?: RecoverySecret.Passphrase(text)

/** Builds the items the backup screens show from the index and what's on this phone. */
class BackupItemSource @Inject constructor(
    private val database: PtgDatabase,
    private val thumbnails: ThumbnailStore,
) {
    fun observe(backups: Flow<List<BackupObjectEntity>>): Flow<List<BackupItem>> = combine(
        backups, database.restore().observe(), database.localMedia().observeAll(), database.previews().observeAll(),
    ) { objects, jobs, media, previews -> build(objects, jobs, media, previews) }.flowOn(Dispatchers.IO)

    private fun build(
        objects: List<BackupObjectEntity>,
        jobs: List<RestoreJobEntity>,
        media: List<LocalMediaEntity>,
        previews: List<PreviewJobEntity>,
    ): List<BackupItem> {
        val jobById = jobs.associateBy { it.objectId }
        val previewById = previews.associateBy { it.objectId }
        val devices = DeviceCopies(media)
        val cached = thumbnails.present()
        // A lost older version is hidden once a usable newer one replaces it.
        val replaced = objects.filter { it.remoteAvailability.isUsable }.mapNotNullTo(HashSet()) { it.previousObjectId }
        return objects
            .filterNot { it.objectId in replaced && !it.remoteAvailability.isUsable }
            .map { backup ->
                val metadata = backup.metadata()
                val (local, uri) = devices.of(backup)
                // A cached copy Android has evicted isn't shown as downloaded.
                val job = jobById[backup.objectId]?.let { job ->
                    if (job.previewPath != null && !File(job.previewPath).isFile) job.copy(previewPath = null) else job
                }
                BackupItem(
                    objectId = backup.objectId,
                    kind = backup.kind,
                    name = metadata.displayName,
                    takenAtMs = metadata.dateTakenMs.takeIf { it > 0 } ?: backup.createdAtMs,
                    sizeBytes = backup.plaintextSize,
                    albumName = metadata.albumName,
                    local = local,
                    remote = backup.remoteAvailability,
                    localUri = uri,
                    job = job,
                    preview = previewById[backup.objectId]?.status,
                    thumbnail = if (uri == null) cached[backup.objectId] else null,
                )
            }
            .sortedWith(compareByDescending<BackupItem> { it.takenAtMs }.thenBy { it.objectId })
    }
}

/** Looks up what this phone has for each backup. */
class DeviceCopies(media: List<LocalMediaEntity>) {
    private val byKey = media.associateBy { it.mediaKey }
    private val linked = media.filter { it.backupObjectId != null }.groupBy { it.backupObjectId }
    private val byContent = media.filter { it.availability == LocalAvailability.AVAILABLE && it.contentSha256 != null }
        .associateBy { it.contentSha256 to it.sizeBytes }

    /** The device state of a backup, and the file with identical content if there is one. */
    fun of(backup: BackupObjectEntity): Pair<LocalAvailability, String?> {
        val rows = (linked[backup.objectId].orEmpty() + listOfNotNull(backup.mediaKey?.let(byKey::get)))
            .distinctBy { it.mediaKey }
        val identical = rows.firstOrNull {
            it.availability == LocalAvailability.AVAILABLE &&
                ((it.backupObjectId == backup.objectId && it.status.hasRemoteCopy) ||
                    it.contentSha256 == backup.plaintextSha256 && it.sizeBytes == backup.plaintextSize)
        } ?: byContent[backup.plaintextSha256 to backup.plaintextSize]
        if (identical != null) return LocalAvailability.AVAILABLE to identical.uri
        val state = when {
            rows.any { it.availability == LocalAvailability.DELETED } -> LocalAvailability.DELETED
            rows.any { it.availability == LocalAvailability.PERMISSION_LOST } -> LocalAvailability.PERMISSION_LOST
            // It was backed up from this phone and the record went with the file.
            rows.isEmpty() && backup.mediaKey != null -> LocalAvailability.DELETED
            else -> LocalAvailability.UNKNOWN
        }
        return state to null
    }
}
