package app.ptgallery.sync

import app.ptgallery.backup.work.BackupScheduler
import app.ptgallery.crypto.RecoverySecret
import app.ptgallery.data.db.RemoteTaskKind
import dagger.Lazy

/**
 * Starts, resumes and cancels the sync and the recovery scan, keeping the saved run and the
 * background work in step. There is at most one run of each.
 */
class RemoteTaskControl(
    private val sync: Lazy<SyncEngine>,
    private val recovery: Lazy<RecoveryEngine>,
    private val scheduler: BackupScheduler,
) {
    fun engine(kind: RemoteTaskKind): RemoteTaskEngine = when (kind) {
        RemoteTaskKind.SYNC -> sync.get()
        RemoteTaskKind.RECOVERY -> recovery.get()
    }

    /** A new run from the beginning; a run already under way continues instead. */
    suspend fun start(kind: RemoteTaskKind, secret: RecoverySecret?, allowOnce: Boolean) {
        val runId = engine(kind).start(secret, allowOnce)
        scheduler.remoteTask(kind, runId, allowOnce)
    }

    /** Continues the last run from its checkpoint. @return false if there's nothing to continue. */
    suspend fun resume(kind: RemoteTaskKind, secret: RecoverySecret?, allowOnce: Boolean): Boolean {
        val runId = engine(kind).resume(secret, allowOnce) ?: return false
        scheduler.remoteTask(kind, runId, allowOnce)
        return true
    }

    /** Recorded first, so the stop counts as the user's even while the work is being stopped. */
    suspend fun cancel(kind: RemoteTaskKind) {
        engine(kind).cancel()
        scheduler.cancelRemoteTask(kind)
    }
}
