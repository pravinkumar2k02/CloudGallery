package app.ptgallery.backup

import app.ptgallery.common.backup.BackupSizeLimit
import app.ptgallery.common.backup.SizeEligibility
import app.ptgallery.common.error.AppException
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.model.LocalAvailability
import app.ptgallery.data.db.LocalMediaEntity
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.media.MediaAccess
import app.ptgallery.data.media.MediaScanner
import app.ptgallery.data.media.MediaSource
import app.ptgallery.data.settings.SettingsStore
import javax.inject.Inject

/**
 * What the Backup tab's "Back up now" queued, and what it left out.
 *
 * @param removedBefore of [queued], files that had been removed from the backup.
 * @param newlySkipped found just now to be over the size limit, or of unknown size.
 * @param sizeSkipped every file left out for its size, including [newlySkipped].
 * @param uploading files being uploaded already.
 */
data class ManualBackupResult(
    val queued: Int = 0,
    val removedBefore: Int = 0,
    val newlySkipped: Int = 0,
    val sizeSkipped: Int = 0,
    val excluded: Int = 0,
    val paused: Int = 0,
    val otherFolders: Int = 0,
    val uploading: Int = 0,
)

/**
 * "Back up now" on the Backup tab. Looks at the phone again, then queues every file that has no
 * backup: new and changed files, files removed from the backup, ones taken out of the queue, and
 * waiting or failed uploads. Excluded files, individually paused ones, files the size limit rules
 * out and folders not chosen for backup are left as they are. Unlike automatic backup, it also
 * takes back what the user removed from the queue, and works while automatic backup is off.
 *
 * It doesn't ask Telegram anything: a file deleted there counts as backed up until a check or a
 * recovery scan has noticed.
 */
class ManualBackup @Inject constructor(
    private val database: PtgDatabase,
    private val repository: BackupRepository,
    private val settings: SettingsStore,
    private val media: MediaSource,
    private val scanner: MediaScanner,
) {
    suspend fun queueMissing(): ManualBackupResult {
        if (media.access() != MediaAccess.NONE) {
            try {
                scanner.scan()
            } catch (_: AppException) {
                // The files already known are still backed up.
            }
        }
        val current = settings.current()
        val folders = current.autoBackupBucketIds
        val queue = database.queue().all().associateBy { it.mediaKey }
        val wanted = ArrayList<LocalMediaEntity>()
        var skipped = 0
        var excluded = 0
        var paused = 0
        var otherFolders = 0
        var uploading = 0
        for (item in database.localMedia().snapshot()) {
            if (item.availability != LocalAvailability.AVAILABLE || item.status.hasRemoteCopy) continue
            // A row kept as DISCOVERED is one the user took out of the queue, so it isn't queued.
            val entry = queue[item.mediaKey]?.takeIf { it.status != BackupStatus.DISCOVERED }
            when {
                item.excluded -> excluded++
                item.status.isSkipped -> skipped++
                entry?.status == BackupStatus.PAUSED -> paused++
                entry?.status?.isActive == true -> uploading++
                // What's already waiting or failed is tried again, whatever its folder.
                entry == null && folders.isNotEmpty() && item.bucketId !in folders -> otherFolders++
                else -> wanted += item
            }
        }
        val removedBefore = wanted.count {
            it.status == BackupStatus.REMOTE_DELETED &&
                BackupSizeLimit.evaluate(it.sizeBytes, current.maxBackupFileBytes) == SizeEligibility.ELIGIBLE
        }
        val result = wanted.map { it.mediaKey }.chunked(500)
            .fold(EnqueueResult()) { total, keys -> total + repository.enqueueDetailed(keys, userInitiated = true) }
        return ManualBackupResult(
            queued = result.queued, removedBefore = removedBefore, newlySkipped = result.skipped,
            sizeSkipped = skipped + result.skipped, excluded = excluded, paused = paused,
            otherFolders = otherFolders, uploading = uploading,
        )
    }
}
