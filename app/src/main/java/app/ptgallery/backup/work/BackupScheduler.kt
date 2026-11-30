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
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import app.ptgallery.common.backup.BackupMode
import app.ptgallery.data.settings.AppSettings
import app.ptgallery.data.settings.SettingsStore
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first

/** All background work, with unique names so that no two chains process the same items. */
interface BackupScheduler {
    suspend fun backupNow()
    suspend fun upload(userInitiated: Boolean, delayMs: Long = 0)
    suspend fun scan()
    suspend fun initialBackup()
    fun setPeriodic(enabled: Boolean)
    fun watchForNewMedia()
    fun restore(allowMobile: Boolean)
    fun faceIndex(chargingOnly: Boolean, idleOnly: Boolean)
    fun cancelFaceIndex()
    fun cancelUploads()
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
    ): OneTimeWorkRequest = OneTimeWorkRequestBuilder<W>()
        .setConstraints(constraints)
        .setInputData(input)
        .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
        .apply {
            if (!constraints.requiresDeviceIdle()) {
                setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            }
        }
        .build()

    /**
     * At most one running and one waiting chain: if work is running, one successor is
     * appended so items queued during the run are not missed.
     */
    private suspend fun policyFor(name: String): ExistingWorkPolicy? {
        val infos = workManager.getWorkInfosForUniqueWorkFlow(name).first()
        val running = infos.any { it.state == WorkInfo.State.RUNNING }
        val waiting = infos.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
        return when {
            running && waiting -> null
            running -> ExistingWorkPolicy.APPEND_OR_REPLACE
            else -> ExistingWorkPolicy.REPLACE
        }
    }

    override suspend fun upload(userInitiated: Boolean, delayMs: Long) {
        val policy = policyFor(UPLOAD) ?: return
        val constraints = WorkConstraints.forUpload(settings.current(), userInitiated)
        workManager.beginUniqueWork(
            UPLOAD, policy,
            request<BackupUploadWorker>(constraints, delayMs, workDataOf(KEY_USER_INITIATED to userInitiated)),
        ).then(request<VerificationWorker>(constraints)).enqueue()
    }

    override suspend fun backupNow() = upload(userInitiated = true)

    override suspend fun scan() {
        val policy = policyFor(SCAN) ?: return
        workManager.enqueueUniqueWork(SCAN, policy, request<MediaScanWorker>())
    }

    override suspend fun initialBackup() {
        workManager.enqueueUniqueWork(INITIAL, ExistingWorkPolicy.KEEP, request<InitialBackupWorker>())
    }

    override fun setPeriodic(enabled: Boolean) {
        if (enabled) {
            workManager.enqueueUniquePeriodicWork(
                PERIODIC, ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<PeriodicBackupWorker>(6, TimeUnit.HOURS).build(),
            )
        } else {
            workManager.cancelUniqueWork(PERIODIC)
        }
        workManager.enqueueUniquePeriodicWork(
            CLEANUP, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<CleanupWorker>(1, TimeUnit.DAYS).build(),
        )
    }

    /** Wakes the app when MediaStore changes, even if it is not running. */
    override fun watchForNewMedia() {
        val constraints = Constraints.Builder()
            .addContentUriTrigger(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true)
            .addContentUriTrigger(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true)
            .setTriggerContentUpdateDelay(1, TimeUnit.MINUTES)
            .setTriggerContentMaxDelay(10, TimeUnit.MINUTES)
            .build()
        val trigger = OneTimeWorkRequestBuilder<MediaScanWorker>()
            .setConstraints(constraints)
            .setInputData(workDataOf(KEY_CONTENT_TRIGGER to true))
            .build()
        // APPEND_OR_REPLACE lets the running trigger worker re-arm itself.
        workManager.enqueueUniqueWork(CONTENT_TRIGGER, ExistingWorkPolicy.APPEND_OR_REPLACE, trigger)
    }

    override fun restore(allowMobile: Boolean) {
        workManager.enqueueUniqueWork(
            RESTORE, ExistingWorkPolicy.APPEND_OR_REPLACE,
            request<RestoreWorker>(
                Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build(),
                input = workDataOf(KEY_ALLOW_MOBILE to allowMobile),
            ),
        )
    }

    override fun faceIndex(chargingOnly: Boolean, idleOnly: Boolean) {
        val constraints = Constraints.Builder()
            .setRequiresCharging(chargingOnly)
            .setRequiresDeviceIdle(idleOnly)
            .setRequiresBatteryNotLow(true)
            .build()
        workManager.enqueueUniqueWork(FACES, ExistingWorkPolicy.REPLACE, request<FaceIndexWorker>(constraints))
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
        const val INITIAL = "ptg-initial"
        const val PERIODIC = "ptg-periodic"
        const val CLEANUP = "ptg-cleanup"
        const val CONTENT_TRIGGER = "ptg-media-trigger"
        const val RESTORE = "ptg-restore"
        const val FACES = "ptg-faces"

        const val KEY_USER_INITIATED = "userInitiated"
        const val KEY_ALLOW_MOBILE = "allowMobile"
        const val KEY_CONTENT_TRIGGER = "contentTrigger"
    }
}
