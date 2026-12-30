package app.ptgallery.update

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.ptgallery.MainActivity
import app.ptgallery.R
import app.ptgallery.data.settings.SettingsStore
import app.ptgallery.di.ApplicationScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Tells the user that a new version exists. Nothing about their photos or account is in it. */
class UpdateNotifications(private val context: Context) {

    fun createChannel() {
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.channel_updates), NotificationManager.IMPORTANCE_LOW),
        )
    }

    fun available(version: String) {
        val allowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (!allowed) return
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_backup)
            .setContentTitle(context.getString(R.string.notification_update_title))
            .setContentText(context.getString(R.string.notification_update_text, version))
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // Permission was revoked between the check and the call.
        }
    }

    private companion object {
        const val CHANNEL = "app_updates"
        const val NOTIFICATION_ID = 47
    }
}

/** Looks for a new release once a day, only while the user has switched that on. It never downloads anything. */
@HiltWorker
class UpdateCheckWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted parameters: WorkerParameters,
    private val updates: UpdateRepository,
    private val settings: SettingsStore,
    private val notifications: UpdateNotifications,
) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        if (!settings.current().updateCheckEnabled) return Result.success()
        val release = updates.checkQuietly() ?: return Result.success()
        if (settings.current().updateNotifiedTag != release.tag) {
            notifications.available(release.version.toString())
            settings.update { it.copy(updateNotifiedTag = release.tag) }
        }
        // A failed check is simply tried again tomorrow.
        return Result.success()
    }
}

/** Keeps the daily check scheduled exactly while the setting is on. */
@Singleton
class UpdateScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: SettingsStore,
    private val updates: UpdateRepository,
    @ApplicationScope private val scope: CoroutineScope,
) {
    fun start() {
        updates.cleanUp()
        scope.launch {
            settings.settings.map { it.updateCheckEnabled }.distinctUntilChanged().collect { enabled ->
                val work = WorkManager.getInstance(context)
                if (enabled) {
                    work.enqueueUniquePeriodicWork(
                        NAME, ExistingPeriodicWorkPolicy.KEEP,
                        PeriodicWorkRequestBuilder<UpdateCheckWorker>(1, TimeUnit.DAYS)
                            .setConstraints(
                                Constraints.Builder()
                                    .setRequiredNetworkType(NetworkType.CONNECTED)
                                    .setRequiresBatteryNotLow(true)
                                    .build(),
                            )
                            .build(),
                    )
                } else {
                    work.cancelUniqueWork(NAME)
                }
            }
        }
    }

    private companion object {
        const val NAME = "update-check"
    }
}
