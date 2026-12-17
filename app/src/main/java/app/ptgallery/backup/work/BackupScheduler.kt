package app.ptgallery.backup.work

import android.content.Context
import android.provider.MediaStore
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import app.ptgallery.common.backup.BackupMode
import app.ptgallery.data.db.RemoteTaskKind
import app.ptgallery.data.settings.AppSettings
import app.ptgallery.data.settings.SettingsStore
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first

/** All background work, with unique names so that no two chains process the same items. */
interface BackupScheduler {
    suspend fun backupNow()
    suspend fun upload(userInitiated: Boolean, delayMs: Long = 0)
    suspend fun scan()

    /** Looks once more shortly, for anything that arrived while a woken run was still busy. */
    fun scanAgain()
    suspend fun initialBackup()

    /** Looks for new files every [everyMinutes] (at least 15), or not at all if null. */
    fun setPeriodic(everyMinutes: Long?)

    /**
     * Wakes the app when photos or videos change, even if it isn't running.
     *
     * @param rearm asked by the run that was just woken, to wait for the next change.
     */
    fun watchForNewMedia(rearm: Boolean = false)
    fun stopWatchingMedia()
    fun restore(allowMobile: Boolean)

    /**
     * Schedules face analysis. A run that is working or about to start is left alone, unless
     * [replace] asks for it to be restarted with new conditions.
     */
    suspend fun faceIndex(chargingOnly: Boolean, idleOnly: Boolean, replace: Boolean = false)

    /** Analyses now because the user asked, without waiting for a charger or an idle phone. */
    fun faceIndexNow()
    fun cancelFaceIndex()
    fun cancelUploads()

    /** Runs a saved sync or recovery scan as foreground work, so it continues with the screen off. */
    suspend fun remoteTask(kind: RemoteTaskKind, runId: String, allowOnce: Boolean, delayMs: Long = 0)
    fun cancelRemoteTask(kind: RemoteTaskKind)

    /** Loads queued thumbnails. */
    suspend fun previews()

    /** Downloads and decrypts one item to view it, continuing even with the screen off. */
    suspend fun openForViewing(objectId: String, allowOnce: Boolean)
    fun cancelOpen(objectId: String)
}

/** What WorkManager says about one queued or running piece of work. */
data class ScheduledRun(val state: WorkInfo.State, val attempts: Int, val constraints: Constraints)

/**
 * Whether to schedule another preview run. A run that is about to start is left alone: replacing
 * it for every tile that scrolls into view would keep restarting it.
 *
 * @return how to schedule it, or null if there's nothing to do.
 */
fun previewPolicy(runs: List<ScheduledRun>, wanted: Constraints): ExistingWorkPolicy? {
    val running = runs.any { it.state == WorkInfo.State.RUNNING }
    val waiting = runs.filter { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
    return when {
        running -> if (waiting.isEmpty()) ExistingWorkPolicy.APPEND_OR_REPLACE else null
        waiting.any { it.attempts == 0 && it.constraints == wanted } -> null
        // Nothing queued, backing off after an interruption, or waiting under old conditions.
        else -> ExistingWorkPolicy.REPLACE
    }
}

/**
 * Whether to schedule face analysis. A run waiting longer and longer after interruptions is
 * replaced, so that new photos aren't held back with it.
 *
 * @return how to schedule it, or null to leave what's there.
 */
fun facePolicy(runs: List<ScheduledRun>, replace: Boolean): ExistingWorkPolicy? {
    if (replace) return ExistingWorkPolicy.REPLACE
    val underWay = runs.any {
        it.state == WorkInfo.State.RUNNING ||
            ((it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED) && it.attempts == 0)
    }
    return if (underWay) null else ExistingWorkPolicy.REPLACE
}

object WorkConstraints {
    /**
     * Network constraints only narrow when work is started. The engine re-checks the real
     * transport before and during every upload, because "unmetered" can be cellular and the
     * network can change while work is running.
     */
    fun forUpload(settings: AppSettings, userInitiated: Boolean): Constraints {
        val network = when {
            settings.backupMode == BackupMode.WIFI_OR_MOBILE ->
                if (settings.allowRoaming) NetworkType.CONNECTED else NetworkType.NOT_ROAMING

            settings.backupMode == BackupMode.MANUAL_ONLY && userInitiated -> NetworkType.CONNECTED
            settings.allowMeteredWifi -> NetworkType.CONNECTED
            else -> NetworkType.UNMETERED
        }
        return Constraints.Builder()
            .setRequiredNetworkType(network)
            .setRequiresCharging(settings.chargingOnly)
            .setRequiresStorageNotLow(true)
            .build()
    }

    /** Reads follow the network settings, unless the user allowed this connection once. */
    fun forDownload(settings: AppSettings, allowOnce: Boolean): Constraints {
        val network = when {
            allowOnce -> NetworkType.CONNECTED
            settings.backupMode == BackupMode.WIFI_OR_MOBILE ->
                if (settings.allowRoaming) NetworkType.CONNECTED else NetworkType.NOT_ROAMING

            settings.backupMode == BackupMode.MANUAL_ONLY && settings.manualMayUseMobile -> NetworkType.CONNECTED
            settings.allowMeteredWifi -> NetworkType.CONNECTED
            else -> NetworkType.UNMETERED
        }
        return Constraints.Builder().setRequiredNetworkType(network).build()
    }
}

class WorkManagerBackupScheduler(
    private val context: Context,
    private val settings: SettingsStore,
) : BackupScheduler {
    private val workManager get() = WorkManager.getInstance(context)

    private inline fun <reified W : ListenableWorker> request(
        constraints: Constraints = Constraints.NONE,
        delayMs: Long = 0,
        input: Data = Data.EMPTY,
        tag: String? = null,
        expedited: Boolean = false,
    ): OneTimeWorkRequest = OneTimeWorkRequestBuilder<W>()
        .setConstraints(constraints)
        .apply { if (expedited) setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST) }
        .setInputData(input)
        .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
        .apply {
            if (!constraints.requiresDeviceIdle()) {
                setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            }
            if (tag != null) addTag(tag)
        }
        .build()

    /**
     * At most one running and one waiting chain: if work is running, one successor is
     * appended so items queued during the run are not missed.
     */
    private suspend fun policyFor(name: String, stage: Class<out ListenableWorker>? = null): ExistingWorkPolicy? {
        // In a chain of stages only the named one counts: the stage that follows a running
        // upload isn't another upload waiting its turn.
        val infos = workManager.getWorkInfosForUniqueWorkFlow(name).first()
            .filter { stage == null || stage.name in it.tags }
        val running = infos.any { it.state == WorkInfo.State.RUNNING }
        val waiting = infos.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
        return when {
            running && waiting -> null
            running -> ExistingWorkPolicy.APPEND_OR_REPLACE
            else -> ExistingWorkPolicy.REPLACE
        }
    }

    override suspend fun upload(userInitiated: Boolean, delayMs: Long) {
        val policy = policyFor(UPLOAD, BackupUploadWorker::class.java) ?: return
        val current = settings.current()
        val constraints = WorkConstraints.forUpload(current, userInitiated)
        // Expedited work starts promptly even with the screen off. Android allows it neither a
        // delay nor a wait for the charger.
        val expedite = current.backupWhileClosed && delayMs == 0L && !current.chargingOnly
        workManager.beginUniqueWork(
            UPLOAD, policy,
            request<BackupUploadWorker>(
                constraints, delayMs, workDataOf(KEY_USER_INITIATED to userInitiated), expedited = expedite,
            ),
        ).then(request<VerificationWorker>(constraints)).enqueue()
    }

    override suspend fun backupNow() = upload(userInitiated = true)

    override suspend fun scan() {
        val policy = policyFor(SCAN) ?: return
        workManager.enqueueUniqueWork(SCAN, policy, request<MediaScanWorker>())
    }

    override fun scanAgain() {
        workManager.enqueueUniqueWork(
            RESCAN, ExistingWorkPolicy.REPLACE, request<MediaScanWorker>(delayMs = RESCAN_DELAY_MS),
        )
    }

    override suspend fun initialBackup() {
        workManager.enqueueUniqueWork(INITIAL, ExistingWorkPolicy.KEEP, request<InitialBackupWorker>())
    }

    override fun setPeriodic(everyMinutes: Long?) {
        if (everyMinutes != null) {
            // UPDATE keeps the schedule when nothing changed, and applies a new interval to the queued run.
            workManager.enqueueUniquePeriodicWork(
                PERIODIC, ExistingPeriodicWorkPolicy.UPDATE,
                PeriodicWorkRequestBuilder<PeriodicBackupWorker>(
                    everyMinutes.coerceAtLeast(MIN_PERIODIC_MINUTES), TimeUnit.MINUTES,
                ).build(),
            )
        } else {
            workManager.cancelUniqueWork(PERIODIC)
        }
        workManager.enqueueUniquePeriodicWork(
            CLEANUP, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<CleanupWorker>(1, TimeUnit.DAYS).build(),
        )
    }

    override fun watchForNewMedia(rearm: Boolean) {
        val constraints = Constraints.Builder()
            .addContentUriTrigger(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true)
            .addContentUriTrigger(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true)
            .setTriggerContentUpdateDelay(NEW_MEDIA_DELAY_SECONDS, TimeUnit.SECONDS)
            // Photos arriving one after another can't put it off for longer than this.
            .setTriggerContentMaxDelay(NEW_MEDIA_MAX_DELAY_SECONDS, TimeUnit.SECONDS)
            .build()
        val trigger = OneTimeWorkRequestBuilder<MediaScanWorker>()
            .setConstraints(constraints)
            .setInputData(workDataOf(KEY_CONTENT_TRIGGER to true))
            .build()
        // Appending lets the running worker re-arm itself. Anyone else leaves a waiting one be;
        // up to 1.3.1 every app start added another to the chain.
        cancelOldWatches()
        val policy = if (rearm) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP
        workManager.enqueueUniqueWork(CONTENT_TRIGGER, policy, trigger)
    }

    override fun stopWatchingMedia() {
        cancelOldWatches()
        workManager.cancelUniqueWork(CONTENT_TRIGGER)
    }

    /** Waits left by older versions keep their old delays, so they're dropped, not kept. */
    private fun cancelOldWatches() = OLD_CONTENT_TRIGGERS.forEach { workManager.cancelUniqueWork(it) }

    override fun restore(allowMobile: Boolean) {
        workManager.enqueueUniqueWork(
            RESTORE, ExistingWorkPolicy.APPEND_OR_REPLACE,
            request<RestoreWorker>(
                Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build(),
                input = workDataOf(KEY_ALLOW_MOBILE to allowMobile),
            ),
        )
    }

    override suspend fun remoteTask(kind: RemoteTaskKind, runId: String, allowOnce: Boolean, delayMs: Long) {
        val name = taskName(kind)
        val running = workManager.getWorkInfosForUniqueWorkFlow(name).first()
            .any { it.state == WorkInfo.State.RUNNING && runId in it.tags }
        val policy = when {
            !running -> ExistingWorkPolicy.REPLACE
            // Asked from inside the run itself, to continue after a wait Telegram requested.
            delayMs > 0 -> ExistingWorkPolicy.APPEND_OR_REPLACE
            else -> return
        }
        val constraints = WorkConstraints.forDownload(settings.current(), allowOnce)
        val input = workDataOf(KEY_RUN_ID to runId)
        val work = when (kind) {
            RemoteTaskKind.SYNC -> request<SyncWorker>(constraints, delayMs, input, runId)
            RemoteTaskKind.RECOVERY -> request<RecoveryWorker>(constraints, delayMs, input, runId)
        }
        workManager.enqueueUniqueWork(name, policy, work)
    }

    override fun cancelRemoteTask(kind: RemoteTaskKind) {
        workManager.cancelUniqueWork(taskName(kind))
    }

    override suspend fun previews() {
        val constraints = WorkConstraints.forDownload(settings.current(), allowOnce = false)
        val runs = workManager.getWorkInfosForUniqueWorkFlow(PREVIEWS).first()
            .map { ScheduledRun(it.state, it.runAttemptCount, it.constraints) }
        val policy = previewPolicy(runs, constraints) ?: return
        workManager.enqueueUniqueWork(PREVIEWS, policy, request<PreviewWorker>(constraints))
    }

    override suspend fun openForViewing(objectId: String, allowOnce: Boolean) {
        val constraints = WorkConstraints.forDownload(settings.current(), allowOnce)
        val input = workDataOf(KEY_OBJECT_ID to objectId, KEY_ALLOW_MOBILE to allowOnce)
        val running = workManager.getWorkInfosForUniqueWorkFlow(openName(objectId)).first()
            .any { it.state == WorkInfo.State.RUNNING }
        // A download already under way carries on. Otherwise it is replaced, because a new request
        // may carry a permission the waiting one didn't have.
        val policy = if (running && !allowOnce) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE
        workManager.enqueueUniqueWork(openName(objectId), policy, request<OpenWorker>(constraints, input = input))
    }

    override fun cancelOpen(objectId: String) {
        workManager.cancelUniqueWork(openName(objectId))
    }

    override suspend fun faceIndex(chargingOnly: Boolean, idleOnly: Boolean, replace: Boolean) {
        val runs = workManager.getWorkInfosForUniqueWorkFlow(FACES).first()
            .map { ScheduledRun(it.state, it.runAttemptCount, it.constraints) }
        // The app asks again on every media change; replacing each time would cancel the run.
        val policy = facePolicy(runs, replace) ?: return
        val constraints = Constraints.Builder()
            .setRequiresCharging(chargingOnly)
            .setRequiresDeviceIdle(idleOnly)
            .setRequiresBatteryNotLow(true)
            .build()
        workManager.enqueueUniqueWork(FACES, policy, request<FaceIndexWorker>(constraints))
    }

    override fun faceIndexNow() {
        val input = workDataOf(KEY_USER_INITIATED to true)
        workManager.enqueueUniqueWork(
            FACES, ExistingWorkPolicy.REPLACE, request<FaceIndexWorker>(Constraints.NONE, input = input),
        )
    }

    override fun cancelFaceIndex() {
        workManager.cancelUniqueWork(FACES)
    }

    override fun cancelUploads() {
        workManager.cancelUniqueWork(UPLOAD)
    }

    companion object {
        const val UPLOAD = "ptg-upload"
        const val SCAN = "ptg-scan"
        const val RESCAN = "ptg-scan-again"

        /** How long after a photo or video appears the closed app looks for it. */
        const val NEW_MEDIA_DELAY_SECONDS = 5L
        const val NEW_MEDIA_MAX_DELAY_SECONDS = 30L
        private const val RESCAN_DELAY_MS = 10_000L

        const val INITIAL = "ptg-initial"
        const val PERIODIC = "ptg-periodic"
        /** The shortest wait Android allows between runs of a repeating job. */
        private const val MIN_PERIODIC_MINUTES = 15L
        const val CLEANUP = "ptg-cleanup"
        /** Renamed whenever its delays change, so that an update replaces the wait already queued. */
        const val CONTENT_TRIGGER = "ptg-media-watch-5s"
        private val OLD_CONTENT_TRIGGERS = listOf("ptg-media-trigger", "ptg-media-watch")
        const val RESTORE = "ptg-restore"
        const val FACES = "ptg-faces"
        const val SYNC = "ptg-sync"
        const val RECOVERY = "ptg-recovery"
        const val PREVIEWS = "ptg-preview"

        fun taskName(kind: RemoteTaskKind) = if (kind == RemoteTaskKind.SYNC) SYNC else RECOVERY

        fun openName(objectId: String) = "ptg-open-$objectId"

        const val KEY_USER_INITIATED = "userInitiated"
        const val KEY_ALLOW_MOBILE = "allowMobile"
        const val KEY_CONTENT_TRIGGER = "contentTrigger"
        const val KEY_RUN_ID = "runId"
        const val KEY_OBJECT_ID = "objectId"
    }
}
