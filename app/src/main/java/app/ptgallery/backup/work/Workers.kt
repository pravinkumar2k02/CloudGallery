package app.ptgallery.backup.work

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import app.ptgallery.backup.BackupEngine
import app.ptgallery.backup.BackupMaintenance
import app.ptgallery.backup.BackupRepository
import app.ptgallery.backup.RunResult
import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.common.model.WaitReason
import app.ptgallery.common.telegram.TelegramAuthState
import app.ptgallery.common.telegram.TelegramGateway
import app.ptgallery.core.AppVisibility
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.db.RemoteTaskKind
import app.ptgallery.data.media.MediaScanner
import app.ptgallery.data.network.NetworkLeases
import app.ptgallery.data.settings.SettingsStore
import app.ptgallery.faces.FaceIndexer
import app.ptgallery.preview.PreviewLoader
import app.ptgallery.restore.RestoreEngine
import app.ptgallery.sync.RemoteTaskControl
import app.ptgallery.sync.TaskResult
import app.ptgallery.ui.common.ErrorText
import app.ptgallery.ui.common.RemoteTaskText
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val MAX_ATTEMPTS = 5

/** Promotes the worker to a foreground service, continuing without one if Android refuses. */
private suspend fun CoroutineWorker.tryForeground(info: ForegroundInfo): Boolean = try {
    setForeground(info)
    true
} catch (e: IllegalStateException) {
    // CancellationException is an IllegalStateException too; stopping the work must still stop it.
    if (e is CancellationException) throw e
    // Includes ForegroundServiceStartNotAllowedException: a background start (Android 12+), or
    // the daily time limit for data-sync services (Android 15+) being used up. The work still
    // runs, limited to the normal background execution window.
    false
}

/** Scans and queues; used by the initial backup, periodic runs and MediaStore triggers. */
private suspend fun scanAndQueue(scanner: MediaScanner, repository: BackupRepository, settings: SettingsStore): Boolean {
    scanner.scan()
    val current = settings.current()
    val queued = if (current.cloudBackupEnabled && current.autoBackupNewMedia) repository.enqueueEligible() else 0
    return queued > 0 || current.catalogDirty
}

@HiltWorker
class InitialBackupWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted parameters: WorkerParameters,
    private val scanner: MediaScanner,
    private val repository: BackupRepository,
    private val settings: SettingsStore,
    private val scheduler: BackupScheduler,
) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = try {
        scanAndQueue(scanner, repository, settings)
        settings.update { it.copy(initialBackupDone = true) }
        scheduler.upload(userInitiated = false)
        Result.success()
    } catch (e: AppException) {
        if (e.error == AppError.MediaPermissionRevoked) Result.failure() else retryOrFail()
    }

    private fun retryOrFail() = if (runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.failure()
}

@HiltWorker
class MediaScanWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted parameters: WorkerParameters,
    private val scanner: MediaScanner,
    private val repository: BackupRepository,
    private val settings: SettingsStore,
    private val scheduler: BackupScheduler,
    private val visibility: AppVisibility,
) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val result = try {
            val queued = scanAndQueue(scanner, repository, settings)
            val current = settings.current()
            val open = visibility.visible.value
            // Woken only to group faces, it leaves uploading until the app is open.
            if (queued && (current.backupWhileClosed || open)) scheduler.upload(userInitiated = false)
            if (current.facesWhileClosed || (current.faceGroupingEnabled && open)) {
                scheduler.faceIndex(current.faceIndexChargingOnly, current.faceIndexNeedsIdle)
            }
            Result.success()
        } catch (e: AppException) {
            if (e.error != AppError.MediaPermissionRevoked && runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.success()
        }
        // A content trigger fires once, so it is re-armed after each run.
        if (inputData.getBoolean(WorkManagerBackupScheduler.KEY_CONTENT_TRIGGER, false) &&
            settings.current().watchesWhileClosed
        ) {
            scheduler.watchForNewMedia(rearm = true)
            // Nothing watches until this run has ended.
            scheduler.scanAgain()
        }
        return result
    }
}

@HiltWorker
class PeriodicBackupWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted parameters: WorkerParameters,
    private val scheduler: BackupScheduler,
    private val settings: SettingsStore,
) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val current = settings.current()
        if (current.cloudBackupEnabled || current.facesWhileClosed) scheduler.scan()
        return Result.success()
    }
}

/** The encryption stage and the Telegram upload stage, run as one supervised pipeline. */
@HiltWorker
class BackupUploadWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted parameters: WorkerParameters,
    private val engine: BackupEngine,
    private val database: PtgDatabase,
    private val settings: SettingsStore,
    private val scheduler: BackupScheduler,
    private val notifications: BackupNotifications,
    private val clock: app.ptgallery.di.Clock,
) : CoroutineWorker(context, parameters) {

    override suspend fun getForegroundInfo(): ForegroundInfo =
        notifications.backupForeground(id, applicationContext.getString(app.ptgallery.R.string.notification_preparing), null)

    override suspend fun doWork(): Result {
        val userInitiated = inputData.getBoolean(WorkManagerBackupScheduler.KEY_USER_INITIATED, false)
        val pending = database.queue().all().filter { it.status.isPending }
        // A foreground service only for work long enough that the user should see it.
        val longRunning = pending.size > LONG_RUN_ITEMS || pending.sumOf { it.bytesTotal } > LONG_RUN_BYTES
        val foreground = longRunning && tryForeground(getForegroundInfo())

        var lastNotified = 0L
        var notifying = foreground
        val result = engine.run(userRequested = userInitiated) { progress ->
            val now = clock.now()
            if (notifying && now - lastNotified > NOTIFY_INTERVAL_MS) {
                lastNotified = now
                val percent = if (progress.totalBytes > 0) (progress.currentBytes * 100 / progress.totalBytes).toInt() else null
                val text = applicationContext.getString(
                    app.ptgallery.R.string.notification_progress, progress.completed, progress.remaining,
                )
                // A refused update must not fail the backup that is being reported on.
                notifying = tryForeground(notifications.backupForeground(id, text, percent))
            }
        }
        when (result) {
            is RunResult.Drained -> result.nextRetryAtMs?.let { reschedule(it - clock.now()) }
            is RunResult.Waiting -> when (result.reason) {
                // Opening the app, or the user, starts it again.
                WaitReason.USER_PAUSED, WaitReason.MANUAL_MODE, WaitReason.APP_CLOSED -> Unit
                WaitReason.FLOOD_WAIT -> reschedule((result.resumeAtMs ?: clock.now()) - clock.now())
                // Constraints hold the work until the network or charger returns; the delay
                // prevents a tight loop when constraints pass but policy still says no.
                else -> reschedule(BLOCKED_RECHECK_MS)
            }

            is RunResult.NeedsAttention -> notifications.attention(ErrorText.message(result.error))
        }
        return Result.success()
    }

    private suspend fun reschedule(delayMs: Long) {
        scheduler.upload(userInitiated = false, delayMs = delayMs.coerceAtLeast(MIN_DELAY_MS))
    }

    private companion object {
        const val LONG_RUN_ITEMS = 10
        const val LONG_RUN_BYTES = 20L * 1024 * 1024
        const val NOTIFY_INTERVAL_MS = 1_000L
        const val BLOCKED_RECHECK_MS = 10 * 60_000L
        const val MIN_DELAY_MS = 5_000L
    }
}

@HiltWorker
class VerificationWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted parameters: WorkerParameters,
    private val maintenance: BackupMaintenance,
    private val gateway: TelegramGateway,
    private val settings: SettingsStore,
    private val clock: app.ptgallery.di.Clock,
) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        // Only when already signed in; verification never prompts or forces a connection.
        if (gateway.authState.value !is TelegramAuthState.Authorized) return Result.success()
        if (settings.current().floodWaitUntilMs > clock.now()) return Result.success()
        return try {
            maintenance.verifyRecent()
            Result.success()
        } catch (_: AppException) {
            // A failed spot check is not a failed backup; the next run checks again.
            Result.success()
        }
    }
}

/** Retries due items, removes stale ciphertext and any plaintext left by a killed process. */
@HiltWorker
class CleanupWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted parameters: WorkerParameters,
    private val maintenance: BackupMaintenance,
    private val restore: RestoreEngine,
    private val database: PtgDatabase,
    private val gateway: TelegramGateway,
    private val scheduler: BackupScheduler,
    private val clock: app.ptgallery.di.Clock,
) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        restore.removeStalePlaintext()
        gateway.start()
        val ready = withTimeoutOrNull(30_000) {
            gateway.authState.first { it != TelegramAuthState.Initializing }
        } is TelegramAuthState.Authorized
        if (ready) maintenance.cleanUp()
        if (database.queue().nextEligible(clock.now(), emptyList()) != null) scheduler.upload(userInitiated = false)
        return Result.success()
    }
}

@HiltWorker
class RestoreWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted parameters: WorkerParameters,
    private val restore: RestoreEngine,
    private val gateway: TelegramGateway,
    private val notifications: BackupNotifications,
    private val leases: NetworkLeases,
) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val text = applicationContext.getString(app.ptgallery.R.string.notification_preparing)
        tryForeground(notifications.restoreForeground(id, text, null))
        val allowMobile = inputData.getBoolean(WorkManagerBackupScheduler.KEY_ALLOW_MOBILE, false)
        leases.hold(allowMobile) {
            gateway.start()
            withTimeoutOrNull(45_000) { gateway.authState.first { it is TelegramAuthState.Authorized } }
            restore.runPending(allowMobile)
        }
        return Result.success()
    }
}

/**
 * Downloads one item so it can be viewed; unique per item, so it never runs twice at once. It
 * works quietly, without a notification: the viewer shows the item as soon as it's ready.
 */
@HiltWorker
class OpenWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted parameters: WorkerParameters,
    private val restore: RestoreEngine,
    private val gateway: TelegramGateway,
    private val previews: PreviewLoader,
    private val leases: NetworkLeases,
) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val objectId = inputData.getString(WorkManagerBackupScheduler.KEY_OBJECT_ID) ?: return Result.success()
        val allowMobile = inputData.getBoolean(WorkManagerBackupScheduler.KEY_ALLOW_MOBILE, false)
        leases.hold(allowMobile) {
            gateway.start()
            withTimeoutOrNull(45_000) { gateway.authState.first { it is TelegramAuthState.Authorized } }
            // The outcome, including any error, is recorded on the restore job the viewer shows.
            restore.restore(objectId, allowMobile)
        }
        previews.adopt(objectId)
        return Result.success()
    }
}

/** Loads queued thumbnails of backups that aren't on this phone. */
@HiltWorker
class PreviewWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted parameters: WorkerParameters,
    private val previews: PreviewLoader,
    private val gateway: TelegramGateway,
    private val leases: NetworkLeases,
) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val finished = leases.hold(allowOnce = false) {
            gateway.start()
            val signedIn = withTimeoutOrNull(45_000) {
                gateway.authState.first { it != TelegramAuthState.Initializing }
            } is TelegramAuthState.Authorized
            // Signed out: queued previews wait until the user signs in again.
            if (signedIn) previews.processPending() else true
        }
        return if (!finished && runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.success()
    }
}

private const val MAX_TASK_ATTEMPTS = 10
private const val TASK_NOTIFY_INTERVAL_MS = 1_000L
private const val MIN_TASK_DELAY_MS = 5_000L

/**
 * Runs a sync or recovery scan as a foreground service, so it keeps its network access and
 * runs on with the screen off or the app closed. Its progress is saved, so it resumes after
 * interruptions, with back-off and a limited number of attempts.
 */
abstract class RemoteTaskWorker(
    context: Context,
    parameters: WorkerParameters,
    private val control: RemoteTaskControl,
    private val kind: RemoteTaskKind,
    private val notifications: BackupNotifications,
    private val scheduler: BackupScheduler,
    private val clock: app.ptgallery.di.Clock,
) : CoroutineWorker(context, parameters) {
    override suspend fun getForegroundInfo(): ForegroundInfo = notifications.taskForeground(
        kind, applicationContext.getString(app.ptgallery.R.string.notification_preparing), null,
    )

    override suspend fun doWork(): Result {
        val runId = inputData.getString(WorkManagerBackupScheduler.KEY_RUN_ID) ?: return Result.success()
        var notifying = tryForeground(getForegroundInfo())
        var lastNotified = 0L
        val engine = control.engine(kind)
        val result = engine.run(runId) { task ->
            val now = clock.now()
            if (notifying && now - lastNotified >= TASK_NOTIFY_INTERVAL_MS) {
                lastNotified = now
                // A refused update must not fail the run that is being reported on.
                notifying = tryForeground(
                    notifications.taskForeground(kind, RemoteTaskText.progress(task), RemoteTaskText.percent(task)),
                )
            }
        }
        return when (result) {
            is TaskResult.WaitForNetwork -> if (runAttemptCount + 1 < MAX_TASK_ATTEMPTS) {
                Result.retry()
            } else {
                engine.giveUp(runId, result.error)
                Result.success()
            }

            is TaskResult.WaitForTelegram -> {
                val allowOnce = engine.current()?.allowOnce == true
                val delay = (result.resumeAtMs - clock.now()).coerceAtLeast(MIN_TASK_DELAY_MS)
                scheduler.remoteTask(kind, runId, allowOnce, delay)
                Result.success()
            }

            is TaskResult.Done, TaskResult.Superseded -> Result.success()
        }
    }
}

@HiltWorker
class SyncWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted parameters: WorkerParameters,
    control: RemoteTaskControl,
    notifications: BackupNotifications,
    scheduler: BackupScheduler,
    clock: app.ptgallery.di.Clock,
) : RemoteTaskWorker(context, parameters, control, RemoteTaskKind.SYNC, notifications, scheduler, clock)

@HiltWorker
class RecoveryWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted parameters: WorkerParameters,
    control: RemoteTaskControl,
    notifications: BackupNotifications,
    scheduler: BackupScheduler,
    clock: app.ptgallery.di.Clock,
) : RemoteTaskWorker(context, parameters, control, RemoteTaskKind.RECOVERY, notifications, scheduler, clock)

/** Handles "Cancel scan" and "Cancel loading" in notifications. Not exported. */
@AndroidEntryPoint
class RemoteTaskCancelReceiver : BroadcastReceiver() {
    @Inject lateinit var control: RemoteTaskControl

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_CANCEL) return
        val kind = RemoteTaskKind.entries.firstOrNull { it.name == intent.getStringExtra(EXTRA_KIND) } ?: return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                control.cancel(kind)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_CANCEL = "app.ptgallery.action.CANCEL_TASK"
        const val EXTRA_KIND = "kind"
    }
}

/**
 * Groups faces. With the app allowed to carry on when closed, a long run shows a notification,
 * so that Android lets it finish instead of cutting it off after a few minutes.
 */
@HiltWorker
class FaceIndexWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted parameters: WorkerParameters,
    private val indexer: FaceIndexer,
    private val settings: SettingsStore,
    private val notifications: BackupNotifications,
    private val clock: app.ptgallery.di.Clock,
) : CoroutineWorker(context, parameters) {
    override suspend fun getForegroundInfo(): ForegroundInfo = notifications.facesForeground(
        id, applicationContext.getString(app.ptgallery.R.string.notification_preparing), null,
    )

    override suspend fun doWork(): Result {
        val mayRunLong = settings.current().facesWhileClosed
        var refused = false
        var lastNotified = 0L

        // Judged as it goes: photos can keep arriving during a run that began small.
        suspend fun report(done: Int) {
            if (!mayRunLong || refused) return
            val now = clock.now()
            if (now - lastNotified < TASK_NOTIFY_INTERVAL_MS) return
            val total = done + indexer.pendingCount()
            if (total <= LONG_RUN_PHOTOS) return
            lastNotified = now
            val text = applicationContext.getString(app.ptgallery.R.string.notification_faces_progress, done, total)
            // A refusal must not stop the analysis being reported on.
            refused = !tryForeground(notifications.facesForeground(id, text, done * 100 / total))
        }

        report(0)
        val userInitiated = inputData.getBoolean(WorkManagerBackupScheduler.KEY_USER_INITIATED, false)
        val result = indexer.indexPending(userInitiated) { done -> report(done) }
        return when {
            // Opening the app starts it again.
            result.stoppedBy == WaitReason.APP_CLOSED -> Result.success()
            // Battery, heat or the charger: it waits, longer each time, and carries on.
            result.stoppedBy != null -> Result.retry()
            result.engineFailed && runAttemptCount < MAX_ATTEMPTS -> Result.retry()
            else -> Result.success()
        }
    }

    private companion object {
        const val LONG_RUN_PHOTOS = 40
    }
}

/** Handles the "Pause" notification action. Not exported. */
@AndroidEntryPoint
class BackupActionReceiver : BroadcastReceiver() {
    @Inject lateinit var repository: BackupRepository

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_PAUSE) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                repository.setPaused(true)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_PAUSE = "app.ptgallery.action.PAUSE_BACKUP"
    }
}
