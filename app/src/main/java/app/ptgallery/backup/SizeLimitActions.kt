package app.ptgallery.backup

import app.ptgallery.backup.work.BackupScheduler
import app.ptgallery.common.backup.BackupSizeLimit
import app.ptgallery.common.error.AppException
import app.ptgallery.data.media.MediaAccess
import app.ptgallery.data.media.MediaScanner
import app.ptgallery.data.media.MediaSource
import app.ptgallery.data.settings.SettingsStore
import javax.inject.Inject

/**
 * What changing the limit did.
 *
 * @param awaitingReevaluation skipped files that now fit but weren't queued, because automatic
 *   backup wouldn't back them up. "Re-evaluate skipped files" queues them.
 */
data class SizeLimitChange(val newlySkipped: Int, val requeued: Int, val awaitingReevaluation: Int = 0)

/** Changing the backup file-size limit, and checking skipped files against it again. */
class SizeLimitActions @Inject constructor(
    private val settings: SettingsStore,
    private val repository: BackupRepository,
    private val media: MediaSource,
    private val scanner: MediaScanner,
    private val scheduler: BackupScheduler,
) {
    /**
     * Waiting uploads that no longer fit are cancelled (an upload in progress finishes), and
     * skipped files that now fit are queued if automatic backup would back them up.
     *
     * @param limitBytes [BackupSizeLimit.NO_LIMIT] or a valid limit.
     */
    suspend fun setLimit(limitBytes: Long): SizeLimitChange {
        require(BackupSizeLimit.isAcceptable(limitBytes)) { "Invalid size limit" }
        settings.update { it.copy(maxBackupFileBytes = limitBytes) }
        val cancelled = repository.applySizeLimit()
        val current = settings.current()
        val requeued = repository.reevaluateSkipped(
            queueThem = current.cloudBackupEnabled && current.autoBackupNewMedia,
            onlyBuckets = current.autoBackupBucketIds,
        )
        if (requeued.queued > 0) scheduler.upload(userInitiated = false)
        return SizeLimitChange(cancelled.skipped, requeued.queued, repository.liftedSkipCount())
    }

    /** "Re-evaluate skipped files": measures files again, then queues those that fit, once each. */
    suspend fun reevaluate(): EnqueueResult {
        if (media.access() != MediaAccess.NONE) {
            try {
                scanner.scan()
            } catch (_: AppException) {
                // The sizes already known are still evaluated.
            }
        }
        val result = repository.reevaluateSkipped(queueThem = settings.current().cloudBackupEnabled)
        if (result.queued > 0) scheduler.upload(userInitiated = false)
        return result
    }
}
