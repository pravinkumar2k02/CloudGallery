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
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.media.MediaScanner
import app.ptgallery.data.settings.SettingsStore
import app.ptgallery.faces.FaceIndexer
import app.ptgallery.restore.RestoreEngine
import app.ptgallery.ui.common.ErrorText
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
) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val result = try {
            if (scanAndQueue(scanner, repository, settings)) scheduler.upload(userInitiated = false)
            val current = settings.current()
            if (current.faceGroupingEnabled) scheduler.faceIndex(current.faceIndexChargingOnly, current.faceIndexIdleOnly)
            Result.success()
        } catch (e: AppException) {
            if (e.error != AppError.MediaPermissionRevoked && runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.success()
        }
        // A content trigger fires once, so it is re-armed after each run.
        if (inputData.getBoolean(WorkManagerBackupScheduler.KEY_CONTENT_TRIGGER, false)) scheduler.watchForNewMedia()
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
        if (settings.current().cloudBackupEnabled) scheduler.scan()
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
                WaitReason.USER_PAUSED, WaitReason.MANUAL_MODE -> Unit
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
) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val text = applicationContext.getString(app.ptgallery.R.string.notification_preparing)
        tryForeground(notifications.restoreForeground(id, text, null))
        gateway.start()
        withTimeoutOrNull(45_000) { gateway.authState.first { it is TelegramAuthState.Authorized } }
        restore.runPending(inputData.getBoolean(WorkManagerBackupScheduler.KEY_ALLOW_MOBILE, false))
        return Result.success()
    }
}

@HiltWorker
class FaceIndexWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted parameters: WorkerParameters,
    private val indexer: FaceIndexer,
) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val result = indexer.indexPending()
        // Blocked by battery or heat: WorkManager retries later with back-off.
        return if (result.stoppedBy != null && runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.success()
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
