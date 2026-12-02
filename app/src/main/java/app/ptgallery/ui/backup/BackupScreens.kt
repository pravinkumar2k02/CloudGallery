package app.ptgallery.ui.backup

import android.app.ActivityManager
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ListAlt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.ptgallery.common.backup.BackupSizeLimit
import app.ptgallery.common.error.AppError
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.telegram.TelegramAuthState
import app.ptgallery.data.db.BackupEventEntity
import app.ptgallery.data.db.EventType
import app.ptgallery.data.db.LocalMediaEntity
import app.ptgallery.data.db.QueueItem
import app.ptgallery.ui.LocalSystemScreens
import app.ptgallery.ui.common.EmptyState
import app.ptgallery.ui.common.ErrorCard
import app.ptgallery.ui.common.ErrorText
import app.ptgallery.ui.common.Formats
import app.ptgallery.ui.common.FormColumn
import app.ptgallery.ui.common.LabelValue
import app.ptgallery.ui.common.MessageEffect
import app.ptgallery.ui.common.NavigationRow
import app.ptgallery.ui.common.ScreenScaffold
import app.ptgallery.ui.common.SectionTitle
import app.ptgallery.ui.common.SkeletonGrid
import app.ptgallery.ui.common.rememberBatteryAccess
import coil.compose.AsyncImage

class DashboardNavigation(
    val apiSetup: () -> Unit,
    val signIn: () -> Unit,
    val encryption: () -> Unit,
    val queue: () -> Unit,
    val history: () -> Unit,
    val restore: () -> Unit,
    val networkSettings: () -> Unit,
)

fun authDescription(auth: TelegramAuthState): String = when (auth) {
    TelegramAuthState.Initializing -> "Connecting"
    TelegramAuthState.NeedsApiCredentials -> "API credentials needed"
    TelegramAuthState.WaitingForPhoneNumber -> "Signed out"
    is TelegramAuthState.WaitingForCode, is TelegramAuthState.WaitingForPassword,
    TelegramAuthState.WaitingForEmailAddress, is TelegramAuthState.WaitingForEmailCode,
    -> "Sign-in in progress"

    is TelegramAuthState.Authorized -> "Signed in"
    is TelegramAuthState.Unsupported -> "Sign-in not supported"
    TelegramAuthState.LoggingOut -> "Signing out"
    TelegramAuthState.SessionExpired -> "Session expired"
    is TelegramAuthState.Failed -> "Connection problem"
}

@Composable
fun DashboardScreen(
    state: BackupUiState,
    navigation: DashboardNavigation,
    onBackupNow: () -> Unit,
    onPause: (Boolean) -> Unit,
    onRetryFailed: () -> Unit,
    onMessageShown: () -> Unit,
) {
    val snackbar = remember { SnackbarHostState() }
    MessageEffect(state.message, snackbar, onMessageShown)
    ScreenScaffold("Backup", snackbar = snackbar, showSettings = true) { padding ->
        if (state.loading) {
            SkeletonGrid(Modifier.padding(padding))
            return@ScreenScaffold
        }
        FormColumn(padding) {
            BackgroundRestrictionWarning()
            if (!state.encryptionReady || !state.telegramReady) SetupCard(state, navigation)
            if (state.encryptionReady && state.whileClosed) BackgroundAccessCard()
            Card(Modifier.fillMaxWidth().testTag("status-card")) {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.CloudDone, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(12.dp))
                        Text(state.nextCondition, style = MaterialTheme.typography.titleMedium, modifier = Modifier.testTag("next-condition"))
                    }
                    Spacer(Modifier.height(12.dp))
                    LabelValue("Photos backed up", state.backedUpPhotos.toString())
                    LabelValue("Videos backed up", state.backedUpVideos.toString())
                    LabelValue("Pending", state.pending.toString())
                    LabelValue("Failed", state.failed.toString())
                    if (state.overLimit.isNotEmpty()) {
                        LabelValue("Skipped by size limit", state.overLimit.size.toString())
                    }
                    if (state.needsAttention.isNotEmpty()) {
                        LabelValue("Needs attention", "${state.needsAttention.size} of unknown size")
                    }
                    if (state.fitsAgain.isNotEmpty()) {
                        LabelValue("Within the limit again", "${state.fitsAgain.size} to re-evaluate")
                    }
                    LabelValue("Encrypted backup size", Formats.bytes(state.encryptedBytes))
                    LabelValue("Network policy", state.policy)
                    LabelValue("Last successful backup", Formats.dateTime(state.lastSuccessMs))
                    LabelValue("Telegram", authDescription(state.auth))
                }
            }
            Button(
                onClick = onBackupNow, enabled = state.encryptionReady,
                modifier = Modifier.fillMaxWidth().testTag("backup-now"),
            ) { Text("Back up now") }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { onPause(!state.paused) }, Modifier.weight(1f).testTag("pause-all")) {
                    Text(if (state.paused) "Resume backup" else "Pause backup")
                }
                OutlinedButton(onClick = onRetryFailed, Modifier.weight(1f), enabled = state.failed > 0) {
                    Text("Retry failed")
                }
            }
            val skippedCount = state.skipped.count { it.status.isSkipped }
            val skippedText = if (skippedCount == 0) "" else ", $skippedCount skipped"
            NavigationRow(
                "Backup queue", Formats.counted(state.queue.size, "item") + skippedText, Icons.AutoMirrored.Filled.ListAlt,
                navigation.queue,
            )
            NavigationRow("Backup history", "What happened and when", Icons.Default.History, navigation.history)
            NavigationRow("Restore", "Browse, download and export your backup", Icons.Default.CloudDownload, navigation.restore)
            NavigationRow("Network and storage", state.policy, Icons.Default.Wifi, navigation.networkSettings)
        }
    }
}

/** Shown when Android's background restriction would stop automatic backup. */
@Composable
private fun BackgroundRestrictionWarning() {
    val context = LocalContext.current
    val systemScreens = LocalSystemScreens.current
    var restricted by remember { mutableStateOf(false) }
    // Re-read on resume, so the warning clears after the user changes the setting.
    LifecycleResumeEffect(Unit) {
        restricted = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            context.getSystemService(ActivityManager::class.java).isBackgroundRestricted
        onPauseOrDispose {}
    }
    if (restricted) {
        ErrorCard(AppError.BackgroundRestricted) {
            systemScreens.expect()
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()),
            )
        }
    }
}

/** Without the exemption Android may hold back backup until the app is opened. */
@Composable
private fun BackgroundAccessCard() {
    val battery = rememberBatteryAccess()
    if (battery.allowed) return
    Card(Modifier.fillMaxWidth().testTag("background-access-card")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("To back up new photos while the app is closed, allow it to work in the background.")
            Button(onClick = battery.request) { Text("Allow background activity") }
        }
    }
}

@Composable
private fun SetupCard(state: BackupUiState, navigation: DashboardNavigation) {
    Card(Modifier.fillMaxWidth().testTag("setup-card")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SectionTitle("Finish setting up")
            val needsApi = state.auth == TelegramAuthState.NeedsApiCredentials
            SetupStepRow("Telegram API credentials", !needsApi, navigation.apiSetup)
            SetupStepRow("Sign in to Telegram", state.telegramReady, navigation.signIn)
            SetupStepRow("Set up encryption", state.encryptionReady, navigation.encryption)
        }
    }
}

@Composable
private fun SetupStepRow(title: String, done: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Icon(
            if (done) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
            contentDescription = if (done) "Done" else "To do",
        )
        Text(title, Modifier.weight(1f).padding(start = 12.dp))
        TextButton(onClick = onClick) { Text(if (done) "Review" else "Start") }
    }
}

/** What the backup queue screen lists. Skipped files aren't failures, so they're listed apart. */
enum class QueueFilter(val label: String) { QUEUE("Queue"), SKIPPED("Skipped: size limit"), ATTENTION("Needs attention") }

@Composable
fun QueueScreen(
    state: BackupUiState,
    onPauseAll: (Boolean) -> Unit,
    onPause: (String) -> Unit,
    onResume: (String) -> Unit,
    onRemove: (String) -> Unit,
    onMessageShown: () -> Unit,
    onReevaluate: () -> Unit,
    onBack: () -> Unit,
) {
    val snackbar = remember { SnackbarHostState() }
    MessageEffect(state.message, snackbar, onMessageShown)
    var filter by rememberSaveable { mutableStateOf(QueueFilter.QUEUE) }
    ScreenScaffold(
        "Backup queue", onBack, snackbar,
        actions = {
            TextButton(onClick = { onPauseAll(!state.paused) }, Modifier.testTag("queue-pause-all")) {
                Text(if (state.paused) "Resume all" else "Pause all")
            }
        },
        showSettings = true,
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                QueueFilter.entries.forEach { option ->
                    val count = when (option) {
                        QueueFilter.QUEUE -> state.queue.size
                        QueueFilter.SKIPPED -> state.sizeLimitList.size
                        QueueFilter.ATTENTION -> state.needsAttention.size
                    }
                    FilterChip(
                        selected = filter == option,
                        onClick = { filter = option },
                        label = { Text("${option.label} ($count)") },
                        modifier = Modifier.testTag("queue-filter-${option.name}"),
                    )
                }
            }
            when (filter) {
                QueueFilter.QUEUE -> QueueList(state, onPause, onResume, onRemove)
                QueueFilter.SKIPPED -> SkippedList(
                    state.sizeLimitList, "No files are over the size limit", "queue-skipped-list", onReevaluate,
                ) { item -> overLimitText(item, state.sizeLimitBytes) }

                QueueFilter.ATTENTION -> SkippedList(
                    state.needsAttention, "Nothing needs attention", "queue-attention-list", onReevaluate,
                ) {
                    "Its size can't be determined, so it isn't uploaded. Open it in a gallery app to check that the " +
                        "file is intact, then re-evaluate."
                }
            }
        }
    }
}

@Composable
private fun QueueList(
    state: BackupUiState,
    onPause: (String) -> Unit,
    onResume: (String) -> Unit,
    onRemove: (String) -> Unit,
) {
    if (state.queue.isEmpty()) {
        EmptyState(Icons.Default.CloudDone, "The queue is empty", "Items waiting to be backed up appear here.")
        return
    }
    LazyColumn(Modifier.fillMaxSize().testTag("queue-list")) {
        item {
            val total = state.queue.sumOf { it.bytesTotal }.coerceAtLeast(1)
            val done = state.queue.sumOf { it.bytesDone }
            Column(Modifier.padding(16.dp)) {
                Text(
                    "${Formats.counted(state.queue.size, "item")}, ${Formats.bytes(done)} of ${Formats.bytes(total)} " +
                        "uploaded in this queue",
                )
                LinearProgressIndicator(
                    progress = { done / total.toFloat() },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                        .semantics { contentDescription = "Total progress ${done * 100 / total} percent" },
                )
                if (state.paused) Text("All uploads are paused.", Modifier.padding(top = 8.dp))
            }
        }
        items(state.queue, key = { it.mediaKey }) { item ->
            QueueRow(item, onPause, onResume, onRemove)
            HorizontalDivider()
        }
    }
}

/** The size of a skipped file next to the current limit. */
fun overLimitText(item: LocalMediaEntity, limitBytes: Long): String {
    if (limitBytes == BackupSizeLimit.NO_LIMIT || item.sizeBytes <= limitBytes) {
        return "${BackupSizeLimit.describe(item.sizeBytes)}. It fits the current limit: re-evaluate to queue it."
    }
    val (size, limit) = BackupSizeLimit.compare(item.sizeBytes, limitBytes)
    return "$size, over the $limit backup size limit"
}

@Composable
private fun SkippedList(
    items: List<LocalMediaEntity>,
    emptyTitle: String,
    tag: String,
    onReevaluate: () -> Unit,
    reason: (LocalMediaEntity) -> String,
) {
    if (items.isEmpty()) {
        EmptyState(Icons.Default.CloudDone, emptyTitle, "Files left out of backup because of their size appear here.")
        return
    }
    LazyColumn(Modifier.fillMaxSize().testTag(tag)) {
        item {
            OutlinedButton(
                onClick = onReevaluate,
                modifier = Modifier.fillMaxWidth().padding(16.dp).testTag("queue-reevaluate"),
            ) { Text("Re-evaluate skipped files") }
        }
        items(items, key = { it.mediaKey }) { item ->
            ListItem(
                modifier = Modifier.testTag("skipped-${item.mediaKey}"),
                leadingContent = {
                    AsyncImage(
                        item.uri, contentDescription = null, contentScale = ContentScale.Crop,
                        modifier = Modifier.size(52.dp).clip(RoundedCornerShape(8.dp)),
                    )
                },
                headlineContent = { Text(item.displayName, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                supportingContent = { Text("${ErrorText.status(item.status)}\n${reason(item)}") },
            )
            HorizontalDivider()
        }
    }
}

fun queueStatusText(item: QueueItem): String {
    val base = ErrorText.status(item.status)
    val reason = item.waitReason?.let(ErrorText::waiting)
    val error = ErrorText.message(item.errorCode)
    return listOfNotNull(base, reason?.takeIf { it != base }, error?.takeIf { item.status.isFailed }).joinToString(". ")
}

@Composable
private fun QueueRow(item: QueueItem, onPause: (String) -> Unit, onResume: (String) -> Unit, onRemove: (String) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp).testTag("queue-${item.mediaKey}"), verticalAlignment = Alignment.CenterVertically) {
        AsyncImage(
            item.uri, contentDescription = null, contentScale = ContentScale.Crop,
            modifier = Modifier.size(52.dp).clip(RoundedCornerShape(8.dp)),
        )
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(item.displayName ?: "Removed item", maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(queueStatusText(item), style = MaterialTheme.typography.bodySmall)
            if (item.status.isActive && item.bytesTotal > 0) {
                val fraction = item.bytesDone / item.bytesTotal.toFloat()
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
                        .semantics { contentDescription = "Upload ${(fraction * 100).toInt()} percent" },
                )
            }
        }
        IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "Queue item actions") }
        DropdownMenu(menu, onDismissRequest = { menu = false }) {
            if (item.status == BackupStatus.PAUSED) {
                DropdownMenuItem(text = { Text("Resume") }, onClick = { menu = false; onResume(item.mediaKey) })
            } else {
                if (item.status.isFailed) {
                    DropdownMenuItem(text = { Text("Retry now") }, onClick = { menu = false; onResume(item.mediaKey) })
                }
                DropdownMenuItem(text = { Text("Pause") }, onClick = { menu = false; onPause(item.mediaKey) })
            }
            DropdownMenuItem(text = { Text("Cancel and remove") }, onClick = { menu = false; onRemove(item.mediaKey) })
        }
    }
}

private fun title(type: EventType): String = when (type) {
    EventType.BACKUP_STARTED -> "Backup started"
    EventType.ITEM_BACKED_UP -> "Item backed up"
    EventType.ITEM_LINKED -> "Already backed up, not uploaded again"
    EventType.ITEM_FAILED -> "Upload failed"
    EventType.ITEM_WAITING -> "Upload waiting"
    EventType.FLOOD_WAIT -> "Telegram asked the app to wait"
    EventType.CATALOG_UPLOADED -> "Encrypted index updated"
    EventType.BACKUP_DELETED -> "Backup deleted"
    EventType.REMOTE_MISSING -> "Backup message removed from Telegram"
    EventType.RESTORE_COMPLETED -> "Item restored"
    EventType.RESTORE_FAILED -> "Restore failed"
    EventType.EXPORTED -> "Exported to gallery"
    EventType.CATALOG_REBUILT -> "Index loaded from Telegram"
    EventType.VERIFICATION_FAILED -> "Verification failed, will upload again"
    EventType.ITEM_SKIPPED_SIZE -> "Skipped: exceeds backup size limit"
    EventType.SYNC_COMPLETED -> "Backup loaded from Telegram"
    EventType.RECOVERY_COMPLETED -> "Recovery scan finished"
    EventType.RECOVERY_CANCELLED -> "Recovery scan cancelled"
    EventType.STALE_ENTRY_REMOVED -> "Unrecoverable entry removed"
}

@Composable
fun HistoryScreen(events: List<BackupEventEntity>?, onBack: () -> Unit) {
    ScreenScaffold("Backup history", onBack, showSettings = true) { padding ->
        when {
            events == null -> SkeletonGrid(Modifier.padding(padding))
            events.isEmpty() -> Box(Modifier.padding(padding)) {
                EmptyState(Icons.Default.History, "No history yet", "Backup and restore activity is listed here.")
            }

            else -> LazyColumn(Modifier.fillMaxSize().padding(padding)) {
                items(events, key = { it.id }) { event ->
                    val detail = listOfNotNull(
                        Formats.dateTime(event.atMs),
                        event.bytes.takeIf { it > 0 }?.let(Formats::bytes),
                        ErrorText.message(event.code),
                    ).joinToString(" · ")
                    ListItem(headlineContent = { Text(title(event.type)) }, supportingContent = { Text(detail) })
                    HorizontalDivider()
                }
            }
        }
    }
}
