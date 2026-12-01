package app.ptgallery.ui.restore

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Healing
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.ptgallery.common.error.AppError
import app.ptgallery.common.gallery.BrowserSelection
import app.ptgallery.common.gallery.ItemAction
import app.ptgallery.common.gallery.ItemGesture
import app.ptgallery.common.recovery.RecoveryCategory
import app.ptgallery.common.recovery.RecoveryNote
import app.ptgallery.common.recovery.RepairAction
import app.ptgallery.data.db.RecoveryActionState
import app.ptgallery.data.db.RemoteTaskEntity
import app.ptgallery.data.db.RemoteTaskPhase
import app.ptgallery.data.db.RemoteTaskStatus
import app.ptgallery.sync.summaryData
import app.ptgallery.ui.common.ConfirmDialog
import app.ptgallery.ui.common.EmptyState
import app.ptgallery.ui.common.ErrorCard
import app.ptgallery.ui.common.ErrorText
import app.ptgallery.ui.common.Formats
import app.ptgallery.ui.common.MessageEffect
import app.ptgallery.ui.common.ScreenScaffold
import app.ptgallery.ui.common.SecureScreen
import coil.compose.AsyncImage

class RecoveryCallbacks(
    val browser: BrowserCallbacks,
    val scan: TaskCardActions,
    val confirmStart: () -> Unit,
    val dismissStart: () -> Unit,
    val openLocal: (String) -> Unit,
    val backUp: (List<String>) -> Unit,
    val removeEntries: (List<String>) -> Unit,
    val clearSelection: () -> Unit,
)

fun categoryLabel(category: RecoveryCategory): String = when (category) {
    RecoveryCategory.DELETED_LOCALLY -> "Deleted from device"
    RecoveryCategory.BACKUP_MISSING -> "Missing from Telegram"
    RecoveryCategory.DISCOVERED -> "Discovered in Telegram"
    RecoveryCategory.NOT_BACKED_UP -> "Not backed up"
    RecoveryCategory.UNRECOVERABLE -> "Unrecoverable"
    RecoveryCategory.PROTECTED -> "Protected"
}

fun categoryDescription(category: RecoveryCategory): String = when (category) {
    RecoveryCategory.DELETED_LOCALLY -> "Deleted from device — backup available."
    RecoveryCategory.BACKUP_MISSING -> "Backup missing — local file available."
    RecoveryCategory.DISCOVERED -> "Backup discovered. It's now part of your backup index."
    RecoveryCategory.NOT_BACKED_UP -> "Not backed up."
    RecoveryCategory.UNRECOVERABLE -> "File unavailable locally and in backup."
    RecoveryCategory.PROTECTED -> "Protected."
}

fun noteText(note: RecoveryNote): String? = when (note) {
    RecoveryNote.NONE -> null
    RecoveryNote.NEVER_ON_THIS_DEVICE -> "Never on this phone"
    RecoveryNote.ALSO_ON_DEVICE -> "Also on this phone"
    RecoveryNote.LOCAL_NOT_VISIBLE -> "The copy on this phone can't be checked (limited access or removed storage)"
    RecoveryNote.REMOTE_CORRUPTED -> "The copy in Telegram is damaged"
    RecoveryNote.EXCLUDED -> "Excluded from backup"
    RecoveryNote.EXCEEDS_SIZE_LIMIT -> "Larger than the backup file-size limit"
    RecoveryNote.SIZE_UNKNOWN -> "Its size can't be determined"
    RecoveryNote.ALREADY_QUEUED -> "Already waiting to upload"
}

fun actionLabel(action: RepairAction): String = when (action) {
    RepairAction.RESTORE -> "Restore"
    RepairAction.BACK_UP -> "Back up now"
    RepairAction.BACK_UP_AGAIN -> "Back up again"
    RepairAction.REMOVE_ENTRY -> "Remove entry…"
}

private fun takenText(state: String?): String? = when (state) {
    RecoveryActionState.RESTORE_QUEUED.name -> "Restore queued"
    RecoveryActionState.BACKUP_QUEUED.name -> "Backup queued"
    else -> null
}

/** What the card says about a finished or stopped scan. */
fun scanOutcomeText(state: RecoveryUiState): String {
    val task = state.task ?: return ""
    val summary = task.summaryData()
    // Only true once the run got past looking at the phone; one cancelled earlier never tried.
    val phoneStepDone = task.phase.ordinal > RemoteTaskPhase.LOCAL_SCAN.ordinal
    return buildString {
        append("Checked ${Formats.counted(state.checked, "item")}; ")
        append(Formats.counted(state.issues, "needs attention.", "need attention."))
        if (summary.discovered.isNotEmpty()) {
            append(" ${Formats.counted(summary.discovered.size, "backup was", "backups were")} discovered.")
        }
        if (summary.locked > 0) {
            append(" ${summary.locked} backup set(s) or file(s) need a different passphrase or recovery key; scan again with it.")
        }
        if (summary.incomplete > 0) {
            val missing = Formats.counted(summary.incomplete, "backup is missing", "backups are missing")
            append(" $missing parts and can't be rebuilt.")
        }
        if (summary.unreadable > 0) append(" ${Formats.counted(summary.unreadable, "file")} couldn't be read.")
        if (phoneStepDone && !summary.localScanned) append(" This phone's files couldn't be checked without media access.")
    }
}

@Composable
fun RecoveryScreen(state: RecoveryUiState, callbacks: RecoveryCallbacks, onBack: () -> Unit) {
    SecureScreen()
    val snackbar = remember { SnackbarHostState() }
    MessageEffect(state.browser.message, snackbar, callbacks.browser.messageShown)
    var category by rememberSaveable { mutableStateOf<RecoveryCategory?>(null) }
    var restoring by rememberSaveable(stateSaver = IdListSaver) { mutableStateOf(emptyList<String>()) }
    var removing by rememberSaveable(stateSaver = IdListSaver) { mutableStateOf(emptyList<String>()) }
    var secret by remember { mutableStateOf("") }
    LaunchedEffect(state.task?.status) { if (state.task?.status == RemoteTaskStatus.COMPLETED) secret = "" }
    val selection = state.browser.selection
    BackHandler(enabled = selection.isNotEmpty()) { callbacks.clearSelection() }

    // Until the user picks one, the first category with something in it is shown.
    val shown = category ?: RecoveryCategory.entries.firstOrNull { (state.counts[it] ?: 0) > 0 }
        ?: RecoveryCategory.DELETED_LOCALLY
    val rows = state.rows.filter { it.result.category == shown }
    val selected = state.rows.filter { it.key in selection }

    ScreenScaffold("Recovery scan", onBack, snackbar, showSettings = true) { padding ->
        if (!state.signedIn && !state.loading) {
            Box(Modifier.padding(padding)) {
                EmptyState(
                    Icons.Default.Lock, "Sign in to Telegram", "Sign in to compare this phone with your backup.",
                    actionLabel = "Sign in", onAction = callbacks.scan.signIn,
                )
            }
            return@ScreenScaffold
        }
        LazyColumn(
            Modifier.fillMaxSize().padding(padding).testTag("recovery-list"),
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {
            item(key = "status") {
                Column(Modifier.padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.browser.error?.let { ErrorCard(it) }
                    ScanCard(state, secret, { secret = it }, callbacks.scan)
                }
            }
            if (state.rows.isNotEmpty()) {
                item(key = "categories") {
                    Row(
                        Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        RecoveryCategory.entries.forEach { option ->
                            FilterChip(
                                selected = shown == option,
                                onClick = { category = option },
                                label = { Text("${categoryLabel(option)} (${state.counts[option] ?: 0})") },
                                modifier = Modifier.testTag("category-${option.name}"),
                            )
                        }
                    }
                }
                item(key = "description") {
                    Text(categoryDescription(shown), Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                }
                if (selection.isNotEmpty()) {
                    item(key = "selection") {
                        RecoverySelectionBar(
                            selected,
                            onRestore = { restoring = it },
                            onBackUp = callbacks.backUp,
                            onRemove = { removing = it },
                            onClear = callbacks.clearSelection,
                        )
                    }
                }
                if (rows.isNotEmpty()) {
                    item(key = "select-all") {
                        TextButton(
                            onClick = { callbacks.browser.select((selection + rows.map { it.key }).toList()) },
                            modifier = Modifier.padding(horizontal = 8.dp).testTag("select-category"),
                        ) { Text("Select all in ${categoryLabel(shown)}") }
                    }
                } else {
                    item(key = "none") {
                        Text("Nothing in this category.", Modifier.padding(16.dp))
                    }
                }
                items(rows, key = { it.key }) { row ->
                    RecoveryResultRow(
                        row, row.key in selection, selection.isNotEmpty(), callbacks,
                        onRestore = { restoring = listOf(row.key) },
                        onRemove = { removing = listOf(row.key) },
                    )
                    HorizontalDivider()
                }
            }
        }
    }

    state.confirmStart?.let { need ->
        ConnectionDialog(need, "A recovery scan", callbacks.confirmStart, callbacks.dismissStart)
    }
    BrowserDialogs(state.browser, restoring, emptyList(), callbacks.browser) { restoring = emptyList() }
    if (removing.isNotEmpty()) {
        ConfirmDialog(
            "Remove ${Formats.counted(removing.size, "unrecoverable entry", "unrecoverable entries")}?",
            "These files are no longer on this phone or in Telegram, so they can't be recovered. Removing the " +
                "entries deletes their leftover Telegram messages and takes them out of your backup index.",
            "Remove",
            onConfirm = {
                callbacks.removeEntries(removing)
                removing = emptyList()
            },
            onDismiss = { removing = emptyList() },
        )
    }
}

@Composable
private fun ScanCard(state: RecoveryUiState, secret: String, onSecret: (String) -> Unit, actions: TaskCardActions) {
    val task = state.task
    Card(Modifier.fillMaxWidth().testTag("scan-card")) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (task == null) {
                Text(
                    "Compares the files on this phone, your backup index and the files in Telegram, and finds what " +
                        "can be restored or backed up again.",
                )
                StartButton("Start scan") { actions.start(secret) }
            } else {
                ScanState(task, state, secret, onSecret, actions)
            }
        }
    }
}

@Composable
private fun ScanState(
    task: RemoteTaskEntity,
    state: RecoveryUiState,
    secret: String,
    onSecret: (String) -> Unit,
    actions: TaskCardActions,
) {
    when (task.status) {
        RemoteTaskStatus.QUEUED, RemoteTaskStatus.RUNNING -> {
            TaskProgress(task, "Scanning")
            Text("Checked ${Formats.counted(state.checked, "item")} so far")
            CancelButton(actions.cancel)
        }

        RemoteTaskStatus.WAITING_NETWORK -> {
            Text("Waiting for a network your settings allow", style = MaterialTheme.typography.titleSmall)
            Text(ErrorText.message(task.errorCode) ?: "The scan continues automatically when one is available.")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = actions.useThisConnection) { Text("Use this connection once") }
                CancelButton(actions.cancel)
            }
        }

        RemoteTaskStatus.WAITING_TELEGRAM -> {
            Text("Telegram asked the app to wait. The scan continues automatically.")
            CancelButton(actions.cancel)
        }

        RemoteTaskStatus.NEEDS_SIGN_IN -> {
            Text("Sign in to Telegram to continue the scan.")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = actions.signIn) { Text("Sign in") }
                OutlinedButton(onClick = actions.resume) { Text("Continue") }
                CancelButton(actions.cancel)
            }
        }

        RemoteTaskStatus.NEEDS_SECRET, RemoteTaskStatus.WRONG_SECRET -> {
            val wrong = task.status == RemoteTaskStatus.WRONG_SECRET
            Text(ErrorText.message(if (wrong) AppError.WrongRecoverySecret else AppError.VaultLocked))
            SecretField(secret, onSecret)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { actions.unlock(secret) }, enabled = secret.isNotEmpty()) { Text("Unlock and continue") }
                CancelButton(actions.cancel)
            }
        }

        RemoteTaskStatus.CANCELLED -> {
            Text("Recovery scan cancelled.", Modifier.testTag("scan-cancelled"), style = MaterialTheme.typography.titleSmall)
            Text(scanOutcomeText(state), Modifier.testTag("scan-outcome"))
            ResumeOrRestart(actions, secret)
        }

        RemoteTaskStatus.FAILED -> {
            Text(ErrorText.message(task.errorCode) ?: "The scan failed.", color = MaterialTheme.colorScheme.error)
            Text(scanOutcomeText(state), Modifier.testTag("scan-outcome"))
            ResumeOrRestart(actions, secret)
        }

        RemoteTaskStatus.COMPLETED -> {
            Text("Scan finished ${Formats.dateTime(task.finishedAtMs ?: 0)}", style = MaterialTheme.typography.titleSmall)
            Text(scanOutcomeText(state), Modifier.testTag("scan-outcome"))
            // A different key can open what stayed locked.
            if (task.summaryData().locked > 0) SecretField(secret, onSecret)
            StartButton("Start new scan") { actions.start(secret) }
        }
    }
}

@Composable
private fun ResumeOrRestart(actions: TaskCardActions, secret: String) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = actions.resume, Modifier.testTag("resume-recovery")) { Text("Resume scan") }
        OutlinedButton(onClick = { actions.start(secret) }, Modifier.testTag("start-recovery")) { Text("Start new scan") }
    }
}

@Composable
private fun StartButton(label: String, onClick: () -> Unit) {
    Button(onClick = onClick, Modifier.testTag("start-recovery")) { Text(label) }
}

@Composable
private fun CancelButton(onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, Modifier.testTag("cancel-recovery")) { Text("Cancel scan") }
}

@Composable
private fun RecoverySelectionBar(
    selected: List<RecoveryRow>,
    onRestore: (List<String>) -> Unit,
    onBackUp: (List<String>) -> Unit,
    onRemove: (List<String>) -> Unit,
    onClear: () -> Unit,
) {
    fun keysWith(vararg actions: RepairAction) = selected.filter { row -> row.actions.any { it in actions } }.map { it.key }
    val restorable = keysWith(RepairAction.RESTORE)
    val backable = keysWith(RepairAction.BACK_UP, RepairAction.BACK_UP_AGAIN)
    val removable = keysWith(RepairAction.REMOVE_ENTRY)
    FlowRow(Modifier.fillMaxWidth().padding(horizontal = 8.dp).testTag("recovery-selection")) {
        Text("${selected.size} selected", Modifier.align(Alignment.CenterVertically).padding(horizontal = 8.dp))
        // Only actions that apply to something selected are offered.
        if (restorable.isNotEmpty()) {
            TextButton(onClick = { onRestore(restorable) }, Modifier.testTag("restore-results")) {
                Text("Restore selected (${restorable.size})")
            }
        }
        if (backable.isNotEmpty()) {
            TextButton(onClick = { onBackUp(backable) }, Modifier.testTag("back-up-results")) {
                Text("Back up selected (${backable.size})")
            }
        }
        if (removable.isNotEmpty()) {
            TextButton(onClick = { onRemove(removable) }, Modifier.testTag("remove-results")) {
                Text("Remove entries… (${removable.size})")
            }
        }
        TextButton(onClick = onClear) { Text("Clear") }
    }
}

@Composable
private fun RecoveryResultRow(
    row: RecoveryRow,
    selected: Boolean,
    selecting: Boolean,
    callbacks: RecoveryCallbacks,
    onRestore: () -> Unit,
    onRemove: () -> Unit,
) {
    fun open() {
        val result = row.result
        // An unrecoverable backup opens too, and the viewer says why there's nothing to show.
        when {
            result.objectId != null -> callbacks.browser.open(result.objectId)
            row.localUri != null && result.mediaKey != null -> callbacks.openLocal(result.mediaKey)
        }
    }
    fun act(gesture: ItemGesture) = when (BrowserSelection.resolve(gesture, selecting)) {
        ItemAction.OPEN -> open()
        ItemAction.TOGGLE -> callbacks.browser.toggle(row.key)
    }
    val details = listOfNotNull(
        row.result.sizeBytes.takeIf { it > 0 }?.let(Formats::bytes),
        noteText(row.result.note),
    ).joinToString(" · ")
    Row(
        Modifier.fillMaxWidth().heightIn(min = 72.dp)
            .testTag("recovery-${row.key}")
            .combinedClickable(
                onClickLabel = if (selecting) "Toggle selection" else "Open",
                onLongClickLabel = "Select",
                onLongClick = { act(ItemGesture.LONG_PRESS) },
                onClick = { act(ItemGesture.TAP) },
            )
            .semantics(mergeDescendants = true) {
                contentDescription = "${row.name}, ${categoryDescription(row.result.category)} $details"
                if (selecting) {
                    this.selected = selected
                } else {
                    customActions = listOf(
                        CustomAccessibilityAction("Select") {
                            act(ItemGesture.LONG_PRESS)
                            true
                        },
                    )
                }
            }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selecting) {
            Checkbox(selected, { act(ItemGesture.CHECKBOX) }, Modifier.testTag("recovery-check-${row.key}"))
        }
        Box(
            Modifier.size(56.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            when {
                row.localUri != null -> AsyncImage(row.localUri, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                row.backup != null -> BackupImage(row.backup, callbacks.browser, showCaption = false)
                else -> Icon(Icons.Default.Image, null)
            }
        }
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(row.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(details, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val taken = takenText(row.result.actionState)
        when {
            taken != null -> Text(taken, style = MaterialTheme.typography.labelMedium)
            !selecting -> row.actions.firstOrNull()?.let { action ->
                TextButton(
                    onClick = {
                        when (action) {
                            RepairAction.RESTORE -> onRestore()
                            RepairAction.BACK_UP, RepairAction.BACK_UP_AGAIN -> callbacks.backUp(listOf(row.key))
                            RepairAction.REMOVE_ENTRY -> onRemove()
                        }
                    },
                    modifier = Modifier.testTag("action-${row.key}"),
                ) { Text(actionLabel(action)) }
            }
        }
    }
}
