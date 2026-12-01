package app.ptgallery.ui.common

import app.ptgallery.data.db.RemoteTaskEntity
import app.ptgallery.data.db.RemoteTaskPhase

/** What a sync or recovery scan is doing, for the screen and the notification. */
object RemoteTaskText {
    fun progress(task: RemoteTaskEntity): String {
        val count = if (task.total > 0) ": ${task.processed.coerceAtMost(task.total)} of ${task.total}" else ""
        return when (task.phase) {
            RemoteTaskPhase.CONNECT -> "Connecting to Telegram"
            RemoteTaskPhase.LOCAL_SCAN -> "Checking the files on this phone"
            RemoteTaskPhase.LIST -> "Finding backup files in Telegram: ${task.processed} found"
            RemoteTaskPhase.CATALOG -> "Reading the encrypted backup index$count"
            RemoteTaskPhase.DISCOVER -> "Rebuilding backups from file headers$count"
            RemoteTaskPhase.VERIFY -> "Checking backups against Telegram$count"
            RemoteTaskPhase.PREVIEWS -> "Downloading encrypted previews$count"
            RemoteTaskPhase.CLASSIFY -> "Checking which files are backed up$count"
            RemoteTaskPhase.DONE -> "Finishing"
        }
    }

    /** Progress within the current step, when it has a known size. */
    fun percent(task: RemoteTaskEntity): Int? =
        if (task.total > 0) (task.processed * 100L / task.total).toInt().coerceIn(0, 100) else null
}
