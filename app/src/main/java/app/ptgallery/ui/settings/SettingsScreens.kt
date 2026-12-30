package app.ptgallery.ui.settings

import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.EnhancedEncryption
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PrivacyTip
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import app.ptgallery.common.backup.BackupMode
import app.ptgallery.common.security.LockTimeout
import app.ptgallery.common.telegram.DestinationType
import app.ptgallery.common.telegram.TelegramAuthState
import app.ptgallery.data.security.KeyBacking
import app.ptgallery.data.security.ProtectionMode
import app.ptgallery.data.settings.AppSettings
import app.ptgallery.data.settings.CheckInterval
import app.ptgallery.data.settings.LookTiming
import app.ptgallery.data.settings.ThemeMode
import app.ptgallery.lock.AuthAvailability
import app.ptgallery.ui.LocalSystemScreens
import app.ptgallery.ui.backup.authDescription
import app.ptgallery.ui.common.ConfirmDialog
import app.ptgallery.ui.common.Formats
import app.ptgallery.ui.common.FormColumn
import app.ptgallery.ui.common.LabelValue
import app.ptgallery.ui.common.MessageEffect
import app.ptgallery.ui.common.NavigationRow
import app.ptgallery.ui.common.RadioRow
import app.ptgallery.ui.common.ScreenScaffold
import app.ptgallery.ui.common.SectionTitle
import app.ptgallery.ui.common.SwitchRow
import app.ptgallery.ui.common.rememberBatteryAccess

class SettingsNavigation(
    val network: () -> Unit,
    val security: () -> Unit,
    val encryption: () -> Unit,
    val account: () -> Unit,
    val faces: () -> Unit,
    val privacy: () -> Unit,
    val diagnostics: () -> Unit,
    val about: () -> Unit,
    val updates: () -> Unit,
)

@Composable
private fun SettingsScreenFrame(
    title: String,
    viewModel: SettingsViewModel,
    state: SettingsUiState,
    onBack: () -> Unit,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    val snackbar = remember { SnackbarHostState() }
    MessageEffect(state.message, snackbar, viewModel::messageShown)
    ScreenScaffold(title, onBack, snackbar) { padding ->
        FormColumn(padding) {
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            content()
        }
    }
}

@Composable
fun SettingsHubScreen(viewModel: SettingsViewModel, state: SettingsUiState, navigation: SettingsNavigation, onBack: () -> Unit) {
    SettingsScreenFrame("Settings", viewModel, state, onBack) {
        NavigationRow("Telegram account", authDescription(state.auth), Icons.Default.AccountCircle, navigation.account)
        NavigationRow(
            "Encryption",
            when (state.vault.mode) {
                null -> "Not set up"
                ProtectionMode.DEVICE_BOUND -> "Device-bound"
                ProtectionMode.RECOVERABLE -> "Recoverable backup"
            },
            Icons.Default.EnhancedEncryption, navigation.encryption,
        )
        NavigationRow(
            "Network, battery and storage", "When uploads may run, and the file-size limit", Icons.Default.Wifi,
            navigation.network,
        )
        NavigationRow("Security", "App lock and restore protection", Icons.Default.Security, navigation.security)
        NavigationRow("Face grouping", "On-device people groups", Icons.Default.Face, navigation.faces)
        NavigationRow("Privacy dashboard", "What stays here and what is uploaded", Icons.Default.PrivacyTip, navigation.privacy)
        NavigationRow("Diagnostics", "Status information for troubleshooting", Icons.Default.BugReport, navigation.diagnostics)
        NavigationRow("App updates", "Version ${app.ptgallery.BuildConfig.VERSION_NAME}; install a newer one from GitHub", Icons.Default.SystemUpdate, navigation.updates)
        NavigationRow("About and licenses", "Version, privacy and open-source notices", Icons.Default.Info, navigation.about)
        SectionTitle("Appearance")
        ThemeMode.entries.forEach { mode ->
            RadioRow(
                when (mode) {
                    ThemeMode.SYSTEM -> "Use system theme"
                    ThemeMode.LIGHT -> "Light"
                    ThemeMode.DARK -> "Dark"
                },
                state.settings.themeMode == mode,
                { viewModel.update { it.copy(themeMode = mode) } },
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            SwitchRow("Dynamic color", state.settings.dynamicColor, { on -> viewModel.update { it.copy(dynamicColor = on) } })
        }
    }
}

private val ITEM_LIMITS_MB = listOf(0, 25, 100, 500, 1000)
private val DAILY_LIMITS_MB = listOf(0, 100, 500, 1000, 5000)

private fun limitLabel(mb: Int) = if (mb == 0) "No limit" else Formats.bytes(mb * AppSettings.MB)

private fun checkIntervalLabel(choice: CheckInterval) = when (choice) {
    CheckInterval.IMMEDIATE -> "Right away"
    CheckInterval.EVERY_15_MINUTES -> "Every 15 minutes"
    CheckInterval.EVERY_30_MINUTES -> "Every 30 minutes"
    CheckInterval.EVERY_HOUR -> "Every hour"
    CheckInterval.EVERY_3_HOURS -> "Every 3 hours"
    CheckInterval.EVERY_6_HOURS -> "Every 6 hours"
    CheckInterval.EVERY_12_HOURS -> "Every 12 hours"
    CheckInterval.DAILY -> "Once a day"
}

private fun checkIntervalNote(choice: CheckInterval) = when (choice) {
    CheckInterval.IMMEDIATE ->
        "Wakes the phone a few seconds after a photo or video is added. Quickest, but uses the most battery"
    CheckInterval.EVERY_15_MINUTES -> "The shortest wait Android allows"
    else -> null
}

@Composable
fun NetworkSettingsScreen(viewModel: SettingsViewModel, state: SettingsUiState, onBack: () -> Unit) {
    val current = state.settings
    val systemScreens = LocalSystemScreens.current
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    SettingsScreenFrame("Network, battery and storage", viewModel, state, onBack) {
        SectionTitle("While the app is closed")
        val background = rememberBatteryAccess()
        SwitchRow(
            "Back up while the app is closed", current.backupWhileClosed,
            { on ->
                viewModel.setBackupWhileClosed(on)
                if (on && !background.allowed) background.request()
            },
            Modifier.testTag("backup-while-closed"),
            description = if (current.backupWhileClosed) {
                "New photos and videos are backed up with the app closed or the screen off, and again " +
                    "after the phone restarts. Nothing can run while the phone is switched off"
            } else {
                "Backup runs only while the app is open"
            },
        )
        if (current.backupWhileClosed) {
            if (!background.allowed) {
                Text(
                    "Android may delay or stop this to save battery.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                )
                OutlinedButton(onClick = background.request, Modifier.testTag("allow-background")) {
                    Text("Allow background activity")
                }
            }
            Text(
                "Some phones also stop apps you swipe away. If backup still waits for you to open the app, " +
                    "turn on Autostart or unrestricted battery use in its settings.",
                style = MaterialTheme.typography.bodySmall,
            )
            TextButton(onClick = background.openAppSettings) { Text("Open app settings") }
        }
        SectionTitle("Back up over")
        RadioRow(
            "Wi-Fi only", current.backupMode == BackupMode.WIFI_ONLY, { viewModel.setBackupMode(BackupMode.WIFI_ONLY) },
            Modifier.testTag("mode-wifi-only"), "Never uploads over mobile data",
        )
        RadioRow(
            "Wi-Fi or mobile data", current.backupMode == BackupMode.WIFI_OR_MOBILE,
            { viewModel.setBackupMode(BackupMode.WIFI_OR_MOBILE) }, Modifier.testTag("mode-wifi-mobile"),
        )
        RadioRow(
            "Manual backup only", current.backupMode == BackupMode.MANUAL_ONLY,
            { viewModel.setBackupMode(BackupMode.MANUAL_ONLY) }, Modifier.testTag("mode-manual"),
            "Uploads only when you tap Back up now",
        )
        SwitchRow(
            "Allow metered Wi-Fi", current.allowMeteredWifi,
            { on -> viewModel.changePolicy { it.copy(allowMeteredWifi = on) } },
            Modifier.testTag("allow-metered"), "Off means unmetered Wi-Fi is required, for example not a phone hotspot",
        )
        SwitchRow(
            "Allow while roaming", current.allowRoaming,
            { on -> viewModel.changePolicy { it.copy(allowRoaming = on) } }, Modifier.testTag("allow-roaming"),
        )
        if (current.backupMode == BackupMode.MANUAL_ONLY) {
            SwitchRow("Manual backups may use mobile data", current.manualMayUseMobile, viewModel::setManualMayUseMobile)
        }
        if (current.networkPolicy.mobilePermitted()) {
            SwitchRow(
                "Pause on mobile data", current.pauseOnMobile,
                { on -> viewModel.changePolicy { it.copy(pauseOnMobile = on) } },
            )
            SectionTitle("Largest item over mobile data")
            ITEM_LIMITS_MB.forEach { limit ->
                RadioRow(
                    limitLabel(limit), current.mobileItemLimitMb == limit,
                    { viewModel.changePolicy { it.copy(mobileItemLimitMb = limit) } },
                )
            }
            SectionTitle("Daily mobile data limit")
            DAILY_LIMITS_MB.forEach { limit ->
                RadioRow(
                    limitLabel(limit), current.mobileDailyLimitMb == limit,
                    { viewModel.changePolicy { it.copy(mobileDailyLimitMb = limit) } },
                )
            }
            val today = java.time.LocalDate.now().toEpochDay()
            Text("Used today by backup: ${Formats.bytes(current.mobileBytesOn(today))}")
        }
        Text(
            "Android's Data Saver and background limits are respected. The network is checked again immediately " +
                "before and throughout every upload.",
            style = MaterialTheme.typography.bodySmall,
        )

        SizeLimitSection(
            current.maxBackupFileBytes, state.skippedCount, viewModel::setSizeLimit, viewModel::reevaluateSkipped,
            state.fitsAgainCount,
        )

        SectionTitle("Automatic backup")
        SwitchRow(
            "Back up photos and videos automatically", current.autoBackupNewMedia,
            { on -> viewModel.changePolicy { it.copy(autoBackupNewMedia = on) } },
            description = "New ones, and ones removed from the backup that are still on this phone. " +
                "To limit this to certain folders, open an album",
        )

        SwitchRow(
            "Find files added from the PC", current.findNewUploads,
            { on -> viewModel.update { it.copy(findNewUploads = on) } },
            Modifier.testTag("find-new-uploads"),
            description = "Files you upload with the Windows program are listed here by themselves: while the app is " +
                "open and, if backup may run while the app is closed, at the times you choose below. Uses the network the " +
                "backup is allowed to use. Off means they appear only after Restore \u2192 Recovery scan",
        )
        if (current.findNewUploads) {
            TimingEditor(
                "How often to look while the app is open",
                "A look with nothing new reads one page of the chat. A shorter time shows PC uploads sooner and uses a " +
                    "little more data and battery.",
                LookTiming.OPEN, current.uploadsLookOpenSeconds, "look-open",
            ) { seconds -> viewModel.update { it.copy(uploadsLookOpenSeconds = seconds) } }
            TimingEditor(
                "How often to look while the app is closed",
                if (current.backupWhileClosed) {
                    "Android won't run a repeating job more often than every 15 minutes, and may run it a little late."
                } else {
                    "Used only while \"Back up while the app is closed\" is on. Android won't run a repeating job more " +
                        "often than every 15 minutes."
                },
                LookTiming.CLOSED, current.uploadsLookClosedSeconds, "look-closed",
            ) { seconds -> viewModel.update { it.copy(uploadsLookClosedSeconds = seconds) } }
        }

        SectionTitle("Check for new files")
        val timerApplies = current.watchesWhileClosed
        Text(
            if (timerApplies) {
                "How often the closed app looks for new photos and videos to back up. Choosing a longer " +
                    "wait saves battery; new files then wait until the next check, or until you open the app."
            } else {
                "Applies to a closed app, and nothing runs then while \"Back up while the app is closed\" is off."
            },
            style = MaterialTheme.typography.bodySmall,
        )
        CheckInterval.entries.forEach { choice ->
            RadioRow(
                checkIntervalLabel(choice), current.checkInterval == choice,
                { viewModel.update { it.copy(checkInterval = choice) } },
                Modifier.testTag("check-${choice.name.lowercase()}"),
                description = checkIntervalNote(choice),
                enabled = timerApplies,
            )
        }
        Text(
            "Android decides the exact time, so a check can run a little late, especially when the phone is " +
                "idle or in battery saver.",
            style = MaterialTheme.typography.bodySmall,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            OutlinedButton(
                onClick = {
                    systemScreens.expect()
                    notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                },
            ) { Text("Allow progress notifications") }
        }

        SectionTitle("Battery and heat")
        SwitchRow(
            "Back up only while charging", current.chargingOnly,
            { on -> viewModel.changePolicy { it.copy(chargingOnly = on) } },
        )
        var battery by remember(current.minimumBatteryPercent) { mutableFloatStateOf(current.minimumBatteryPercent.toFloat()) }
        Text("Minimum battery when not charging: ${battery.toInt()}%")
        Slider(
            battery, { battery = it }, valueRange = 0f..80f, steps = 15,
            onValueChangeFinished = { viewModel.changePolicy { it.copy(minimumBatteryPercent = battery.toInt()) } },
            modifier = Modifier.semantics { contentDescription = "Minimum battery percent" },
        )
        SwitchRow(
            "Pause in battery saver", current.pauseInBatterySaver,
            { on -> viewModel.changePolicy { it.copy(pauseInBatterySaver = on) } },
        )
        SwitchRow(
            "Pause when the device is hot", current.pauseWhenHot,
            { on -> viewModel.changePolicy { it.copy(pauseWhenHot = on) } },
        )

        SectionTitle("Storage")
        LabelValue("Encrypted files waiting to upload", Formats.bytes(state.storage.ciphertextBytes))
        LabelValue("Restore downloads and previews (private)", Formats.bytes(state.storage.restoreBytes))
        LabelValue("Local index", Formats.bytes(state.storage.databaseBytes))
        LabelValue("Free space", Formats.bytes(state.storage.freeBytes))
        OutlinedButton(onClick = viewModel::clearPreviews, Modifier.fillMaxWidth()) { Text("Clear restore cache") }
        OutlinedButton(onClick = viewModel::clearTemporaryFiles, Modifier.fillMaxWidth()) { Text("Remove stale temporary files") }
    }
    if (state.mobileWarningFor != null) {
        ConfirmDialog(
            "Use mobile data for backup?",
            "Photos and especially videos can use a lot of mobile data and may cost money on your plan. You can set " +
                "per-item and daily limits after enabling it.",
            "Allow mobile data",
            onConfirm = viewModel::confirmMobileWarning,
            onDismiss = viewModel::dismissMobileWarning,
        )
    }
}

private fun LockTimeout.label() = when (this) {
    LockTimeout.IMMEDIATELY -> "Immediately, whenever you leave the screen"
    LockTimeout.ON_BACKGROUND -> "When the app goes to the background"
    LockTimeout.AFTER_1_MINUTE -> "After 1 minute"
    LockTimeout.AFTER_5_MINUTES -> "After 5 minutes"
    LockTimeout.AFTER_15_MINUTES -> "After 15 minutes"
}

@Composable
fun SecuritySettingsScreen(viewModel: SettingsViewModel, state: SettingsUiState, onEncryption: () -> Unit, onBack: () -> Unit) {
    val current = state.settings
    SettingsScreenFrame("Security", viewModel, state, onBack) {
        if (state.lockAvailability != AuthAvailability.AVAILABLE) {
            Text("Set up a screen lock or biometric in Android settings to use these options.")
        }
        SwitchRow(
            "App lock", current.appLockEnabled, viewModel::setAppLock,
            Modifier.testTag("app-lock"), "Require authentication to open the app",
            enabled = state.lockAvailability == AuthAvailability.AVAILABLE || current.appLockEnabled,
        )
        if (current.appLockEnabled) {
            SectionTitle("Lock")
            LockTimeout.entries.forEach { timeout ->
                RadioRow(timeout.label(), current.lockTimeout == timeout, { viewModel.update { it.copy(lockTimeout = timeout) } })
            }
            SwitchRow(
                "Block screenshots and recents preview", current.blockScreenshots,
                { on -> viewModel.update { it.copy(blockScreenshots = on) } },
            )
        }
        SwitchRow("Allow device PIN, pattern or password", current.allowDeviceCredential, viewModel::setAllowDeviceCredential)
        SwitchRow(
            "Authenticate before restore and previews", current.requireAuthForRestore, viewModel::setRequireAuthForRestore,
            Modifier.testTag("require-auth-restore"), "Proven by an Android Keystore key that requires authentication",
            enabled = state.lockAvailability == AuthAvailability.AVAILABLE || current.requireAuthForRestore,
        )
        Text(
            "These controls protect against someone using your unlocked phone. Biometrics are not the encryption: " +
                "background backup uses a device-sealed key without a prompt.",
            style = MaterialTheme.typography.bodySmall,
        )
        SectionTitle("Keys")
        LabelValue(
            "Device key storage",
            when (state.keyBacking) {
                KeyBacking.STRONGBOX -> "StrongBox secure element"
                KeyBacking.TRUSTED_HARDWARE -> "Hardware-backed keystore"
                KeyBacking.SOFTWARE -> "Software keystore (no secure hardware)"
                KeyBacking.UNKNOWN -> "Not yet created"
            },
        )
        OutlinedButton(onClick = onEncryption, Modifier.fillMaxWidth()) { Text("Encryption and recovery") }
    }
}

@Composable
fun AccountScreen(
    viewModel: SettingsViewModel,
    state: SettingsUiState,
    onSignIn: () -> Unit,
    onApiSetup: () -> Unit,
    onBack: () -> Unit,
) {
    var confirmLogout by rememberSaveable { mutableStateOf(false) }
    SettingsScreenFrame("Telegram account", viewModel, state, onBack) {
        LabelValue("Status", authDescription(state.auth))
        Button(onClick = onSignIn, Modifier.fillMaxWidth()) {
            Text(if (state.auth is TelegramAuthState.Authorized) "Account details" else "Sign in")
        }
        OutlinedButton(onClick = onApiSetup, Modifier.fillMaxWidth()) { Text("Telegram API setup") }
        if (state.auth is TelegramAuthState.Authorized) {
            SectionTitle("Backup destination")
            Text("Current: ${state.settings.destinationTitle.ifBlank { "Saved Messages" }}")
            Text(
                "Only Saved Messages, or a private channel or group that you created and in which you're the only " +
                    "member, can be used. This is checked again before every backup run.",
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedButton(onClick = viewModel::loadDestinations, Modifier.fillMaxWidth(), enabled = !state.busy) {
                Text("Show eligible chats")
            }
            state.destinations?.forEach { destination ->
                RadioRow(
                    destination.title,
                    destination.chatId == state.settings.destinationChatId ||
                        (state.settings.destinationChatId == 0L && destination.type == DestinationType.SAVED_MESSAGES),
                    { viewModel.chooseDestination(destination) },
                    description = when (destination.type) {
                        DestinationType.SAVED_MESSAGES -> "Default"
                        DestinationType.PRIVATE_CHANNEL -> "Private channel"
                        DestinationType.PRIVATE_GROUP -> "Private group"
                    },
                )
            }
            TextButton(onClick = { confirmLogout = true }) { Text("Log out of Telegram") }
        }
    }
    if (confirmLogout) {
        ConfirmDialog(
            "Log out of Telegram?",
            "Uploads stop and the local Telegram session is removed. Your encrypted backup stays in Telegram.",
            "Log out",
            onConfirm = { confirmLogout = false; viewModel.logOut() },
            onDismiss = { confirmLogout = false },
        )
    }
}

@Composable
fun PrivacyScreen(viewModel: SettingsViewModel, state: SettingsUiState, onBack: () -> Unit) {
    var confirmFaces by rememberSaveable { mutableStateOf(false) }
    var deletionStep by rememberSaveable { mutableIntStateOf(0) }
    var typed by rememberSaveable { mutableStateOf("") }
    SettingsScreenFrame("Privacy dashboard", viewModel, state, onBack) {
        SectionTitle("Stays on this device")
        Text(
            "• Your original photos and videos (never deleted or changed by backup)\n" +
                "• Thumbnails of backups, and downloaded previews for up to a day, in this app's private cache\n" +
                "• Face images (never stored) and face measurements (${state.faceCount} faces, encrypted database)\n" +
                "• The local index, history and settings\n" +
                "• Encryption keys, sealed by Android Keystore\n" +
                "• Your Telegram session, in private storage\n" +
                "• Passphrase and recovery key: never stored at all",
        )
        SectionTitle("Sent to Telegram")
        Text(
            "• Encrypted media parts and an encrypted index (${state.backedUpObjects} backed-up versions)\n" +
                "• Inside the encryption: file names, folders, dates, albums, a small thumbnail and, if enabled, person names\n" +
                "• Readable by Telegram: random file names, a fixed caption, file sizes, photo or video type of each " +
                "part, upload times and your account\n" +
                "• During sign-in: your phone number, login code and any two-step password, handled by Telegram's library",
        )
        SectionTitle("Not collected")
        Text(
            "No ads, analytics or crash reporting. No contacts or location tracking. ML Kit's usage-metric sender " +
                "is removed from this app.",
        )
        SwitchRow(
            "Include person names in the encrypted index", state.settings.includePeopleInCatalog,
            { on -> viewModel.update { it.copy(includePeopleInCatalog = on, catalogDirty = it.catalogDirty || it.cloudBackupEnabled) } },
        )
        SwitchRow(
            "Remove location from exported copies by default", state.settings.removeLocationOnExport,
            { on -> viewModel.update { it.copy(removeLocationOnExport = on) } },
            description = "Affects exports only. Encrypted originals keep their metadata.",
        )
        SectionTitle("Delete data")
        OutlinedButton(onClick = { confirmFaces = true }, Modifier.fillMaxWidth()) { Text("Delete local face data…") }
        OutlinedButton(
            onClick = { deletionStep = 1; typed = "" }, enabled = !state.busy,
            modifier = Modifier.fillMaxWidth().testTag("delete-all-backups"),
        ) { Text("Delete all Telegram backups…") }
    }
    if (confirmFaces) {
        ConfirmDialog(
            "Delete local face data?",
            "Groups, names and face measurements are deleted and face grouping is turned off. Media is not affected.",
            "Delete",
            onConfirm = { confirmFaces = false; viewModel.deleteFaceData() },
            onDismiss = { confirmFaces = false },
        )
    }
    when (deletionStep) {
        1 -> ConfirmDialog(
            "Delete every backup? (1 of 3)",
            "This removes every file this app uploaded to Telegram, including the encrypted index. Deleted backups " +
                "can't be recovered by anyone. Originals on this device are not touched, but anything that exists " +
                "only in the backup will be gone forever. Automatic backup is turned off, so they aren't uploaded " +
                "again.",
            "Continue",
            onConfirm = { deletionStep = 2 },
            onDismiss = { deletionStep = 0 },
        )

        2 -> AlertDialog(
            onDismissRequest = { deletionStep = 0 },
            title = { Text("Type DELETE (2 of 3)") },
            text = { OutlinedTextField(typed, { typed = it }, label = { Text("Type DELETE") }, singleLine = true) },
            confirmButton = {
                TextButton(onClick = { deletionStep = 3 }, enabled = typed == "DELETE") { Text("Continue") }
            },
            dismissButton = { TextButton(onClick = { deletionStep = 0 }) { Text("Cancel") } },
        )

        3 -> ConfirmDialog(
            "Last chance (3 of 3)",
            "Permanently delete all Telegram backups now?",
            "Permanently delete",
            onConfirm = { deletionStep = 0; viewModel.deleteAllBackups() },
            onDismiss = { deletionStep = 0 },
        )
    }
}
