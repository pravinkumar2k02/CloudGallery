package app.ptgallery.backup.work

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.ForegroundInfo
import androidx.work.WorkManager
import app.ptgallery.MainActivity
import app.ptgallery.R
import java.util.UUID

/** Notification text never includes file names or any other media detail. */
class BackupNotifications(private val context: Context) {

    fun createChannels() {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(PROGRESS_CHANNEL, context.getString(R.string.channel_progress), NotificationManager.IMPORTANCE_LOW),
        )
        manager.createNotificationChannel(
            NotificationChannel(ATTENTION_CHANNEL, context.getString(R.string.channel_attention), NotificationManager.IMPORTANCE_DEFAULT),
        )
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun progress(title: String, text: String, percent: Int?, workId: UUID, pausable: Boolean): Notification {
        val builder = NotificationCompat.Builder(context, PROGRESS_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_backup)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp())
            .setProgress(100, percent ?: 0, percent == null)
        if (pausable) {
            val pause = PendingIntent.getBroadcast(
                context, 1,
                Intent(context, BackupActionReceiver::class.java).setAction(BackupActionReceiver.ACTION_PAUSE),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(0, context.getString(R.string.action_pause), pause)
        }
        builder.addAction(
            0, context.getString(R.string.action_cancel),
            WorkManager.getInstance(context).createCancelPendingIntent(workId),
        )
        return builder.build()
    }

    fun backupForeground(workId: UUID, text: String, percent: Int?): ForegroundInfo =
        foreground(BACKUP_ID, progress(context.getString(R.string.notification_backup_title), text, percent, workId, true))

    fun restoreForeground(workId: UUID, text: String, percent: Int?): ForegroundInfo =
        foreground(RESTORE_ID, progress(context.getString(R.string.notification_restore_title), text, percent, workId, false))

    private fun foreground(id: Int, notification: Notification): ForegroundInfo =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(id, notification)
        }

    fun attention(message: String) {
        val allowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (!allowed) return
        val notification = NotificationCompat.Builder(context, ATTENTION_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_backup)
            .setContentTitle(context.getString(R.string.notification_attention_title))
            .setContentText(message)
            .setAutoCancel(true)
            .setContentIntent(openApp())
            .build()
        try {
            NotificationManagerCompat.from(context).notify(ATTENTION_ID, notification)
        } catch (_: SecurityException) {
            // Permission was revoked between the check and the call.
        }
    }

    companion object {
        const val PROGRESS_CHANNEL = "backup_progress"
        const val ATTENTION_CHANNEL = "backup_attention"
        const val BACKUP_ID = 41
        const val RESTORE_ID = 42
        const val ATTENTION_ID = 43
    }
}
