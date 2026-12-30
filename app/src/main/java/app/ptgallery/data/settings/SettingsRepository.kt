package app.ptgallery.data.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import app.ptgallery.common.backup.ConditionSettings
import app.ptgallery.common.backup.NetworkPolicySettings
import app.ptgallery.common.gallery.MediaSort
import app.ptgallery.common.gallery.VideoAspect
import app.ptgallery.common.security.LockTimeout
import app.ptgallery.common.backup.BackupMode
import app.ptgallery.common.backup.BackupSizeLimit
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

enum class ThemeMode { SYSTEM, LIGHT, DARK }

enum class DuplicatePolicy { SKIP, KEEP_BOTH, REPLACE }

/**
 * How the closed app finds new photos and videos. [IMMEDIATE] has Android wake it a few seconds
 * after each change, which is quick but costs the most battery. The others look on a timer instead,
 * and Android won't run a repeating job more often than every 15 minutes.
 */
enum class CheckInterval(val minutes: Long?) {
    IMMEDIATE(null),
    EVERY_15_MINUTES(15),
    EVERY_30_MINUTES(30),
    EVERY_HOUR(60),
    EVERY_3_HOURS(3 * 60),
    EVERY_6_HOURS(6 * 60),
    EVERY_12_HOURS(12 * 60),
    DAILY(24 * 60),
}

/** Preferences only. Secrets are never stored here; see SecretStore. */
@Serializable
data class AppSettings(
    val onboardingComplete: Boolean = false,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val dynamicColor: Boolean = true,

    /** Set once encryption is configured and, for recoverable mode, the recovery key is confirmed. */
    val cloudBackupEnabled: Boolean = false,
    val autoBackupNewMedia: Boolean = true,
    /** How often the closed app looks for new files; see [CheckInterval]. */
    val checkInterval: CheckInterval = CheckInterval.IMMEDIATE,
    /** Off: backup runs only while the app is on screen. */
    val backupWhileClosed: Boolean = true,
    /** Albums included in automatic backup; empty means every album. */
    val autoBackupBucketIds: Set<String> = emptySet(),
    val queuePaused: Boolean = false,

    /** How the Photos tab, the Videos tab and album screens are sorted; each remembers its own. */
    val photoSort: MediaSort = MediaSort.NEWEST,
    val videoSort: MediaSort = MediaSort.NEWEST,
    val albumSort: MediaSort = MediaSort.NEWEST,
    /** How videos are fitted to the screen; kept from one video to the next. */
    val videoAspect: VideoAspect = VideoAspect.BEST_FIT,

    val backupMode: BackupMode = BackupMode.WIFI_ONLY,
    val allowMeteredWifi: Boolean = false,
    val allowRoaming: Boolean = false,
    val pauseOnMobile: Boolean = false,
    val manualMayUseMobile: Boolean = false,
    val mobileItemLimitMb: Int = 0,
    val mobileDailyLimitMb: Int = 0,
    val mobileWarningAcknowledged: Boolean = false,

    /**
     * Only files this size or smaller are backed up, in bytes (binary units). Zero, the
     * default, means no limit. Applies to photos and videos, whatever the network.
     */
    val maxBackupFileBytes: Long = BackupSizeLimit.NO_LIMIT,

    val chargingOnly: Boolean = false,
    val minimumBatteryPercent: Int = 15,
    val pauseInBatterySaver: Boolean = true,
    val pauseWhenHot: Boolean = true,

    val faceDisclosureAccepted: Boolean = false,
    val faceGroupingEnabled: Boolean = false,
    val faceIndexChargingOnly: Boolean = false,
    val faceIndexIdleOnly: Boolean = false,
    /** Off: faces are grouped only while the app is on screen. */
    val faceGroupingWhileClosed: Boolean = true,
    /** Which repair of the stored face index has run; see FaceIndexer.repair. */
    val faceIndexRevision: Int = 0,
    val includePeopleInCatalog: Boolean = true,

    val appLockEnabled: Boolean = false,
    val lockTimeout: LockTimeout = LockTimeout.ON_BACKGROUND,
    val allowDeviceCredential: Boolean = true,
    val requireAuthForRestore: Boolean = false,
    val blockScreenshots: Boolean = true,

    val destinationChatId: Long = 0,
    val destinationTitle: String = "",
    val destinationIsSavedMessages: Boolean = true,

    val duplicatePolicy: DuplicatePolicy = DuplicatePolicy.SKIP,
    val removeLocationOnExport: Boolean = false,

    /**
     * Look in the backup chat for files that were added from elsewhere (the Windows program's
     * upload) and list them without a recovery scan. On unless the user turns it off.
     */
    val findNewUploads: Boolean = true,

    /** Seconds between looks for such files while the app is on screen; see [LookTiming.OPEN]. */
    val uploadsLookOpenSeconds: Long = LookTiming.OPEN.defaultSeconds,

    /** Seconds between looks while the app is closed (needs backup while closed); see [LookTiming.CLOSED]. */
    val uploadsLookClosedSeconds: Long = LookTiming.CLOSED.defaultSeconds,

    // Operational state
    val telegramWasAuthorized: Boolean = false,
    val floodWaitUntilMs: Long = 0,
    val mobileUsageDay: Long = 0,
    val mobileUsageBytes: Long = 0,
    val lastSuccessfulBackupMs: Long = 0,
    val lastScanMs: Long = 0,
    val initialBackupDone: Boolean = false,
    val catalogDirty: Boolean = false,
    /** Largest upload part, lowered if Telegram rejects a size. 0 = default. */
    val partSizeCapBytes: Long = 0,
    /** The chat, and the newest message in it, that the look for new uploads has already covered. */
    val uploadsSeenChatId: Long = 0,
    val uploadsSeenMessageId: Long = 0,
    val lastUploadsCheckMs: Long = 0,

    /** Look for a new app version about once a day (off until the user asks for it). */
    val updateCheckEnabled: Boolean = false,
    val lastUpdateCheckMs: Long = 0,
    /** The release a notification was already shown for, so that it appears once. */
    val updateNotifiedTag: String = "",
) {
    val networkPolicy: NetworkPolicySettings
        get() = NetworkPolicySettings(
            mode = backupMode,
            allowMeteredWifi = allowMeteredWifi,
            allowRoaming = allowRoaming,
            pauseOnMobile = pauseOnMobile,
            manualMayUseMobile = manualMayUseMobile,
            mobileItemLimitBytes = mobileItemLimitMb.takeIf { it > 0 }?.let { it * MB },
            mobileDailyLimitBytes = mobileDailyLimitMb.takeIf { it > 0 }?.let { it * MB },
        )

    /** Face grouping is on and carries on with the app closed. */
    val facesWhileClosed: Boolean get() = faceGroupingEnabled && faceGroupingWhileClosed

    /** A phone is idle only when the app isn't in use, so waiting for that needs closed-app grouping. */
    val faceIndexNeedsIdle: Boolean get() = faceIndexIdleOnly && faceGroupingWhileClosed

    /** Something has to hear about new photos while the app is closed. */
    val watchesWhileClosed: Boolean get() = backupWhileClosed || facesWhileClosed

    /** Android is asked to wake the app at each change, rather than on a timer. */
    val wakesOnChange: Boolean get() = watchesWhileClosed && checkInterval == CheckInterval.IMMEDIATE

    /**
     * Minutes between timed looks while closed, or null for none. Waking on every change still
     * keeps a slow look as a safety net, for a change that Android didn't report.
     */
    val timedCheckMinutes: Long?
        get() = if ((backupWhileClosed && cloudBackupEnabled) || facesWhileClosed) {
            checkInterval.minutes ?: SAFETY_NET_MINUTES
        } else {
            null
        }

    val conditions: ConditionSettings
        get() = ConditionSettings(chargingOnly, minimumBatteryPercent, pauseInBatterySaver, pauseWhenHot)

    fun mobileBytesOn(epochDay: Long): Long = if (mobileUsageDay == epochDay) mobileUsageBytes else 0

    companion object {
        const val MB = 1024L * 1024
        const val SAFETY_NET_MINUTES = 6 * 60L
    }
}

interface SettingsStore {
    val settings: Flow<AppSettings>
    suspend fun current(): AppSettings
    suspend fun update(transform: (AppSettings) -> AppSettings)
}

/** One versioned JSON document in Preferences DataStore: atomic updates, tolerant of new fields. */
class DataStoreSettings(private val store: DataStore<Preferences>) : SettingsStore {
    private val key = stringPreferencesKey("settings_v1")
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        coerceInputValues = true
    }

    override val settings: Flow<AppSettings> = store.data
        .catch { if (it is IOException) emit(androidx.datastore.preferences.core.emptyPreferences()) else throw it }
        .map { decode(it[key]) }
        .distinctUntilChanged()

    override suspend fun current(): AppSettings = settings.first()

    override suspend fun update(transform: (AppSettings) -> AppSettings) {
        store.edit { prefs ->
            prefs[key] = json.encodeToString(AppSettings.serializer(), transform(decode(prefs[key])))
        }
    }

    /** Unreadable settings fall back to defaults: cloud backup off and mobile data never used. */
    private fun decode(text: String?): AppSettings = text?.let {
        runCatching { json.decodeFromString(AppSettings.serializer(), it) }.getOrNull()
    } ?: AppSettings()
}
