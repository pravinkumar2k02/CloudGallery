package app.ptgallery.ui.settings

import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.work.WorkManager
import app.ptgallery.BuildConfig
import app.ptgallery.backup.UploadSupervisor
import app.ptgallery.backup.work.WorkManagerBackupScheduler
import app.ptgallery.common.security.LogRedactor
import app.ptgallery.common.telegram.TelegramGateway
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.media.MediaSource
import app.ptgallery.data.network.DeviceConditionsProvider
import app.ptgallery.data.network.NetworkStatusProvider
import app.ptgallery.data.settings.SettingsStore
import app.ptgallery.faces.FaceIndexer
import app.ptgallery.ui.LocalSystemScreens
import app.ptgallery.ui.backup.authDescription
import app.ptgallery.ui.common.Formats
import app.ptgallery.ui.common.FormColumn
import app.ptgallery.ui.common.LabelValue
import app.ptgallery.ui.common.ScreenScaffold
import app.ptgallery.ui.common.SectionTitle
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Only counts, states and codes: nothing here identifies the user or their media. */
@HiltViewModel
class DiagnosticsViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val database: PtgDatabase,
    private val gateway: TelegramGateway,
    private val network: NetworkStatusProvider,
    private val conditions: DeviceConditionsProvider,
    private val media: MediaSource,
    private val settings: SettingsStore,
    private val supervisor: UploadSupervisor,
    private val faces: FaceIndexer,
) : ViewModel() {

    private val mutableReport = MutableStateFlow<List<Pair<String, String>>>(emptyList())
    val report: StateFlow<List<Pair<String, String>>> = mutableReport.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            val current = settings.current()
            val queue = database.queue().all().groupingBy { it.status.name }.eachCount()
            val catalog = database.backup().observeLatestCatalog().first()
            val events = database.events().observeRecent(10).first()
            val workStates = WorkManager.getInstance(context)
                .getWorkInfosForUniqueWorkFlow(WorkManagerBackupScheduler.UPLOAD).first()
                .joinToString { it.state.name }
            val snapshot = network.current()
            val device = conditions.current()
            val power = context.getSystemService(PowerManager::class.java)
            val restricted = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                context.getSystemService(ActivityManager::class.java).isBackgroundRestricted
            mutableReport.value = listOf(
                "App version" to "${BuildConfig.VERSION_NAME} (${BuildConfig.BUILD_TYPE})",
                "Android" to "API ${Build.VERSION.SDK_INT}",
                "Telegram client" to if (gateway.isFake) "FAKE (development)" else "TDLib",
                "TDLib version" to dev.g000sha256.tdl.TdlClient.TDL_VERSION,
                "Telegram state" to authDescription(gateway.authState.value),
                "Media access" to media.access().name,
                "Network" to "${snapshot.transport}, validated=${snapshot.validated}, metered=${snapshot.metered}, " +
                    "roaming=${snapshot.roaming}, dataSaver=${snapshot.dataSaverRestricted}",
                "Power" to "charging=${device.charging}, battery=${device.batteryPercent}%, " +
                    "saver=${device.powerSaveMode}, hot=${device.thermallyThrottled}",
                "Battery optimisation" to if (power.isIgnoringBatteryOptimizations(context.packageName)) "Exempt" else "Active",
                "Background restricted" to restricted.toString(),
                "Upload blocked by" to (supervisor.blockingReason(current, false, 0, 0)?.name ?: "Nothing"),
                "Upload work" to workStates.ifEmpty { "None" },
                "Queue" to queue.entries.joinToString { "${it.key}=${it.value}" }.ifEmpty { "Empty" },
                "Flood wait until" to if (current.floodWaitUntilMs > System.currentTimeMillis()) {
                    Formats.dateTime(current.floodWaitUntilMs)
                } else {
                    "None"
                },
                "Last media scan" to Formats.dateTime(current.lastScanMs),
                "Last backup" to Formats.dateTime(current.lastSuccessfulBackupMs),
                "Index version" to (catalog?.let { "${it.sequence} (${it.objectCount} items)" } ?: "None uploaded"),
                "Face model" to faces.modelId,
                "Recent events" to events.joinToString("\n") { "${it.type}${it.code?.let { c -> " $c" }.orEmpty()}" }
                    .ifEmpty { "None" },
            )
        }
    }

    fun asText(): String = LogRedactor.redact(report.value.joinToString("\n") { "${it.first}: ${it.second}" })
}

@Composable
fun DiagnosticsScreen(viewModel: DiagnosticsViewModel, onBack: () -> Unit) {
    val report by viewModel.report.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val systemScreens = LocalSystemScreens.current
    ScreenScaffold("Diagnostics", onBack) { padding ->
        FormColumn(padding) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Text(
                    "If background backup stalls, check the battery restrictions your device applies to this app.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            report.forEach { (label, value) -> LabelValue(label, value) }
            OutlinedButton(onClick = viewModel::refresh, Modifier.fillMaxWidth()) { Text("Refresh") }
            OutlinedButton(
                onClick = {
                    context.getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText("Diagnostics", viewModel.asText()))
                },
                Modifier.fillMaxWidth(),
            ) { Text("Copy redacted report") }
            OutlinedButton(
                onClick = {
                    systemScreens.expect()
                    context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                },
                Modifier.fillMaxWidth(),
            ) { Text("Open battery optimisation settings") }
        }
    }
}

@Composable
fun AboutScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val licenses = remember {
        runCatching { context.assets.open("licenses.txt").bufferedReader().use { it.readText() } }
            .getOrDefault("License notices are in THIRD_PARTY_NOTICES.md.")
    }
    ScreenScaffold("About", onBack) { padding ->
        FormColumn(padding) {
            Text("Private Telegram Gallery ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.titleLarge)
            Text(
                "An independent app, not made or endorsed by Telegram or Google. It encrypts photos and videos on this " +
                    "device and stores only the encrypted files in your own Telegram account.",
            )
            SectionTitle("Privacy")
            Text(
                "No analytics, ads or crash reporting. Face grouping runs on this device. Telegram can see that " +
                    "encrypted files were uploaded, their sizes and times, but not their contents or names.",
            )
            SectionTitle("Limitations")
            Text(
                "This app has not had a professional security audit. Don't make it the only copy of anything you " +
                    "can't afford to lose. A rooted or compromised phone can capture data while it is in use.",
            )
            SectionTitle("Open-source licenses")
            Text(licenses, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
        }
    }
}
