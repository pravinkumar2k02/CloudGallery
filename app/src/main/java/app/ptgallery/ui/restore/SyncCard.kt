package app.ptgallery.ui.restore

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.ptgallery.common.error.AppError
import app.ptgallery.data.db.RemoteTaskEntity
import app.ptgallery.data.db.RemoteTaskPhase
import app.ptgallery.data.db.RemoteTaskStatus
import app.ptgallery.sync.ConnectionNeed
import app.ptgallery.sync.summaryData
import app.ptgallery.ui.common.ErrorText
import app.ptgallery.ui.common.Formats
import app.ptgallery.ui.common.RemoteTaskText

/** What the user can do with a sync or recovery scan from its card. */
class TaskCardActions(
    val start: (secret: String) -> Unit,
    val unlock: (secret: String) -> Unit,
    val resume: () -> Unit,
    val useThisConnection: () -> Unit,
    val cancel: () -> Unit,
    val signIn: () -> Unit,
)

/** The secret field both cards show when a backup needs its key. Never saved. */
@Composable
fun SecretField(secret: String, onSecret: (String) -> Unit) {
    OutlinedTextField(
        secret, onSecret, label = { Text("Backup passphrase or recovery key") },
        singleLine = true, visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth().testTag("restore-secret"),
    )
}

@Composable
fun TaskProgress(task: RemoteTaskEntity, headline: String) {
    // Queued work isn't running yet: Android starts it when, for example, an allowed network is back.
    val queued = task.status == RemoteTaskStatus.QUEUED
    val waiting = if (task.phase == RemoteTaskPhase.CONNECT) "Waiting to start" else "Waiting to continue"
    Text(
        if (queued) waiting else headline, Modifier.testTag("task-headline"),
        style = MaterialTheme.typography.titleSmall,
    )
    Text(
        if (queued) {
            "It runs as soon as Android allows, for example once a network your settings allow is available."
        } else {
            RemoteTaskText.progress(task)
        },
        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
    val percent = if (queued) null else RemoteTaskText.percent(task)
    if (percent == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
    } else {
        LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth())
    }
}

fun syncHeadline(task: RemoteTaskEntity): String =
    if (task.phase == RemoteTaskPhase.PREVIEWS) "Downloading encrypted previews" else "Syncing metadata"

/** What a finished sync found. */
fun syncSummaryText(task: RemoteTaskEntity): String {
    val summary = task.summaryData()
    return buildString {
        append("Loaded ${Formats.counted(summary.backups, "backup")}")
        if (summary.newestIndexAtMs > 0) append(" from the index of ${Formats.dateTime(summary.newestIndexAtMs)}")
        append(".")
        if (summary.corruptedCatalogs > 0) append(" ${summary.corruptedCatalogs} newer damaged index(es) were skipped.")
        if (summary.locked > 0) append(" ${summary.locked} backup set(s) need a different passphrase or recovery key.")
        if (summary.missing > 0) append(" ${Formats.counted(summary.missing, "is", "are")} missing from Telegram.")
        if (summary.corrupted > 0) append(" ${Formats.counted(summary.corrupted, "is", "are")} damaged.")
    }
}

/** "Load from Telegram": one button, and every state it can be in. */
@Composable
fun SyncCard(
    task: RemoteTaskEntity?,
    secret: String,
    onSecret: (String) -> Unit,
    actions: TaskCardActions,
    modifier: Modifier = Modifier,
) {
    Card(modifier.fillMaxWidth().testTag("sync-card")) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (task == null) IdleSync(null, secret, actions) else SyncState(task, secret, onSecret, actions)
        }
    }
}

@Composable
private fun SyncState(task: RemoteTaskEntity, secret: String, onSecret: (String) -> Unit, actions: TaskCardActions) {
    when (task.status) {
        RemoteTaskStatus.QUEUED, RemoteTaskStatus.RUNNING -> {
            TaskProgress(task, syncHeadline(task))
            OutlinedButton(onClick = actions.cancel, Modifier.testTag("cancel-sync")) { Text("Cancel loading") }
        }

        RemoteTaskStatus.WAITING_NETWORK -> {
            Text("Waiting for a network your settings allow", style = MaterialTheme.typography.titleSmall)
            Text(ErrorText.message(task.errorCode) ?: "It continues automatically when one is available.")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = actions.useThisConnection) { Text("Use this connection once") }
                OutlinedButton(onClick = actions.cancel, Modifier.testTag("cancel-sync")) { Text("Cancel loading") }
            }
        }

        RemoteTaskStatus.WAITING_TELEGRAM -> {
            Text("Telegram asked the app to wait. Loading continues automatically.")
            OutlinedButton(onClick = actions.cancel, Modifier.testTag("cancel-sync")) { Text("Cancel loading") }
        }

        RemoteTaskStatus.NEEDS_SIGN_IN -> {
            Text("Sign in to Telegram to continue.")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = actions.signIn) { Text("Sign in") }
                OutlinedButton(onClick = actions.resume) { Text("Continue") }
            }
        }

        RemoteTaskStatus.NEEDS_SECRET, RemoteTaskStatus.WRONG_SECRET -> {
            val wrong = task.status == RemoteTaskStatus.WRONG_SECRET
            Text(
                ErrorText.message(if (wrong) AppError.WrongRecoverySecret else AppError.VaultLocked),
                Modifier.testTag("restore-error"),
            )
            if (task.summaryData().deviceBound > 0) {
                Text("A backup protected by a device-bound key can only be opened on the device that made it.")
            }
            SecretField(secret, onSecret)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { actions.unlock(secret) }, enabled = secret.isNotEmpty(),
                    modifier = Modifier.testTag("load-backup"),
                ) { Text("Unlock backup") }
                TextButton(onClick = actions.cancel) { Text("Cancel") }
            }
        }

        RemoteTaskStatus.COMPLETED, RemoteTaskStatus.CANCELLED, RemoteTaskStatus.FAILED ->
            IdleSync(task, secret, actions)
    }
}

/** Before a sync, and after one ended. */
@Composable
private fun IdleSync(task: RemoteTaskEntity?, secret: String, actions: TaskCardActions) {
    when (task?.status) {
        RemoteTaskStatus.COMPLETED -> Text(syncSummaryText(task), Modifier.testTag("sync-summary"))
        RemoteTaskStatus.CANCELLED -> Text("Loading cancelled. Nothing that was loaded was removed.")
        RemoteTaskStatus.FAILED -> {
            Text(
                ErrorText.message(task.errorCode) ?: "Loading failed.",
                Modifier.testTag("restore-error"), color = MaterialTheme.colorScheme.error,
            )
            val code = task.errorCode
            if (code == AppError.CatalogNotFound.code || code == AppError.CatalogCorrupted.code) {
                Text("A recovery scan can rebuild the backup from the uploaded files.")
            }
        }

        else -> Text("Load your backup, its albums and previews from Telegram.")
    }
    val resumable = task?.status == RemoteTaskStatus.CANCELLED || task?.status == RemoteTaskStatus.FAILED
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { actions.start(secret) }, Modifier.testTag("load-backup")) { Text("Load from Telegram") }
        if (resumable) OutlinedButton(onClick = actions.resume, Modifier.testTag("resume-sync")) { Text("Resume") }
    }
}

/** Asked before a large read on a metered connection, or one the settings rule out. */
@Composable
fun ConnectionDialog(need: ConnectionNeed, what: String, onContinue: () -> Unit, onDismiss: () -> Unit) {
    val text = if (need == ConnectionNeed.OVERRIDE) {
        "Your network settings don't allow downloads on this connection. $what can use a lot of data. Continuing " +
            "allows it for this run only."
    } else {
        "This connection is metered. $what can use a lot of data and may cost money on your plan."
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Use this connection?") },
        text = { Text(text) },
        confirmButton = { TextButton(onClick = onContinue, Modifier.testTag("confirm-connection")) { Text("Continue") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
