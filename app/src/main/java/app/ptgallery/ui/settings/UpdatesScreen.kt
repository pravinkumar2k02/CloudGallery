package app.ptgallery.ui.settings

import android.content.Intent
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.ptgallery.BuildConfig
import app.ptgallery.data.network.NetworkStatusProvider
import app.ptgallery.data.settings.SettingsStore
import app.ptgallery.ui.LocalSystemScreens
import app.ptgallery.ui.common.ConfirmDialog
import app.ptgallery.ui.common.Formats
import app.ptgallery.ui.common.FormColumn
import app.ptgallery.ui.common.LabelValue
import app.ptgallery.ui.common.ScreenScaffold
import app.ptgallery.ui.common.SectionTitle
import app.ptgallery.ui.common.SwitchRow
import app.ptgallery.update.UpdateRepository
import app.ptgallery.update.UpdateState
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class UpdatesUiState(
    val installedVersion: String = BuildConfig.VERSION_NAME,
    val update: UpdateState = UpdateState.Idle,
    val autoCheck: Boolean = false,
    val lastCheckMs: Long = 0,
    val installsSupported: Boolean = true,
)

@HiltViewModel
class UpdatesViewModel @Inject constructor(
    private val updates: UpdateRepository,
    private val settings: SettingsStore,
    private val network: NetworkStatusProvider,
) : ViewModel() {

    val state: StateFlow<UpdatesUiState> = combine(updates.state, settings.settings) { update, current ->
        UpdatesUiState(
            update = update, autoCheck = current.updateCheckEnabled, lastCheckMs = current.lastUpdateCheckMs,
            installsSupported = updates.installsSupported,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), UpdatesUiState())

    fun check() = updates.check()

    fun install() = updates.install()

    fun cancel() = updates.cancel()

    /** Whether the download would use a metered connection, which the user is asked about first. */
    fun onMeteredNetwork(): Boolean = network.current().metered

    fun canInstall(): Boolean = updates.canInstall()

    fun permissionScreen(): Intent = updates.installPermissionScreen()

    /** Back from Android's "install unknown apps" screen: carry on, but only if that is what was awaited. */
    fun onResumed() {
        if (updates.state.value is UpdateState.NeedsPermission && updates.canInstall()) updates.resume()
    }

    /** The user chose to install the file that was already downloaded and checked. */
    fun installDownloaded() = updates.resume()

    fun setAutoCheck(on: Boolean) {
        viewModelScope.launch { settings.update { it.copy(updateCheckEnabled = on) } }
    }
}

/** What the screen can ask for; the view model implements it, tests use stand-ins. */
class UpdatesActions(
    val check: () -> Unit,
    val install: () -> Unit,
    val installDownloaded: () -> Unit,
    val cancel: () -> Unit,
    val allowInstalls: () -> Unit,
    val setAutoCheck: (Boolean) -> Unit,
    val onMeteredNetwork: () -> Boolean,
)

@Composable
fun UpdatesScreen(viewModel: UpdatesViewModel, onBack: () -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val systemScreens = LocalSystemScreens.current
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.onResumed() }
    val actions = remember(viewModel) {
        UpdatesActions(
            check = viewModel::check,
            install = viewModel::install,
            installDownloaded = {
                systemScreens.expect()
                viewModel.installDownloaded()
            },
            cancel = viewModel::cancel,
            allowInstalls = {
                systemScreens.expect()
                context.startActivity(viewModel.permissionScreen())
            },
            setAutoCheck = viewModel::setAutoCheck,
            onMeteredNetwork = viewModel::onMeteredNetwork,
        )
    }
    UpdatesContent(state, actions, onBack)
}

@Composable
fun UpdatesContent(state: UpdatesUiState, actions: UpdatesActions, onBack: () -> Unit) {
    var confirmMetered by remember { mutableStateOf(false) }

    val update = state.update
    // Starting the download asks first on a metered connection, because the file is large.
    val startInstall = {
        if (actions.onMeteredNetwork()) confirmMetered = true else actions.install()
    }

    val offered = (update as? UpdateState.Available)?.release ?: (update as? UpdateState.Failed)?.release
    if (confirmMetered && offered != null) {
        ConfirmDialog(
            title = "Download on this connection?",
            text = "This connection may be metered. The update is ${Formats.bytes(offered.apk.sizeBytes)}.",
            confirmLabel = "Download",
            onConfirm = {
                confirmMetered = false
                actions.install()
            },
            onDismiss = { confirmMetered = false },
        )
    }

    ScreenScaffold("App updates", onBack) { padding ->
        FormColumn(padding) {
            LabelValue("Installed version", state.installedVersion)
            if (state.lastCheckMs > 0) LabelValue("Last checked", Formats.dateTime(state.lastCheckMs))

            when (update) {
                UpdateState.Idle -> Text("Check GitHub for a newer version of Cloud Gallery.")
                UpdateState.Checking -> {
                    Text("Checking…")
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }

                is UpdateState.UpToDate -> Text("You have the newest version.")
                is UpdateState.Available -> ReleaseCard(update) {
                    Button(onClick = startInstall, Modifier.fillMaxWidth().testTag("download-update")) {
                        Text("Download and install")
                    }
                }

                is UpdateState.Downloading -> {
                    Text("Downloading version ${update.release.version}…")
                    LinearProgressIndicator(
                        progress = { if (update.totalBytes > 0) update.receivedBytes.toFloat() / update.totalBytes else 0f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "${Formats.bytes(update.receivedBytes)} of ${Formats.bytes(update.totalBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedButton(onClick = actions.cancel, Modifier.fillMaxWidth().testTag("cancel-update")) { Text("Cancel") }
                }

                is UpdateState.Verifying -> {
                    Text("Checking the downloaded file…")
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }

                is UpdateState.NeedsPermission -> {
                    Text("Version ${update.release.version} is downloaded and checked.")
                    Text(
                        "Android needs your permission before this app may install updates. Tap the button, switch on " +
                            "“Allow from this source”, then come back.",
                    )
                    Button(onClick = actions.allowInstalls, Modifier.fillMaxWidth().testTag("allow-installs")) {
                        Text("Allow installing updates")
                    }
                    OutlinedButton(onClick = actions.cancel, Modifier.fillMaxWidth()) { Text("Discard download") }
                }

                is UpdateState.Ready -> {
                    Text("Version ${update.release.version} is downloaded and checked.")
                    Button(onClick = actions.installDownloaded, Modifier.fillMaxWidth().testTag("install-now")) {
                        Text("Install now")
                    }
                    OutlinedButton(onClick = actions.cancel, Modifier.fillMaxWidth()) { Text("Discard download") }
                }

                is UpdateState.Installing -> {
                    Text("Waiting for Android to install version ${update.release.version}. Confirm on the screen that appears.")
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }

                is UpdateState.Failed -> {
                    Text(update.message, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("update-error"))
                    if (update.release != null) {
                        Button(onClick = startInstall, Modifier.fillMaxWidth().testTag("retry-update")) { Text("Try again") }
                    }
                }
            }

            val busy = update is UpdateState.Checking || update is UpdateState.Downloading ||
                update is UpdateState.Verifying || update is UpdateState.Installing
            OutlinedButton(onClick = actions.check, Modifier.fillMaxWidth().testTag("check-update"), enabled = !busy) {
                Text("Check for updates")
            }
            if (!state.installsSupported) {
                Text(
                    "This is a debug build, which can look for updates but cannot install them.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            SwitchRow(
                "Check automatically", state.autoCheck, actions.setAutoCheck,
                Modifier.testTag("auto-check"),
                description = "Looks about once a day and shows a notification when there is a newer version. " +
                    "Nothing is downloaded or installed without your tap",
            )

            SectionTitle("Privacy and safety")
            Text(
                "Checking asks github.com for the newest release of this app, without any account or key. " +
                    "Your photos, account and backups are not involved. An update is installed only if it comes from " +
                    "GitHub, matches the size and checksum in the release, and is signed with the same key as the app " +
                    "you have now. Android also asks you to confirm before it installs.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun ReleaseCard(update: UpdateState.Available, action: @Composable () -> Unit) {
    val release = update.release
    Text("Version ${release.version} is available", style = MaterialTheme.typography.titleMedium)
    Text(
        "${Formats.bytes(release.apk.sizeBytes)}" + if (release.publishedAt.isNotEmpty()) " · released ${release.publishedAt}" else "",
        style = MaterialTheme.typography.bodySmall,
    )
    if (release.notes.isNotBlank()) Text(release.notes, style = MaterialTheme.typography.bodyMedium)
    action()
}
