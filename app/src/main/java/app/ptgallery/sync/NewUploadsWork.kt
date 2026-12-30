package app.ptgallery.sync

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.ptgallery.backup.work.BackupScheduler
import app.ptgallery.core.AppVisibility
import app.ptgallery.core.SafeLog
import app.ptgallery.data.settings.AppSettings
import app.ptgallery.data.settings.LookTiming
import app.ptgallery.data.settings.SettingsStore
import app.ptgallery.di.ApplicationScope
import dagger.Lazy
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * One look for files uploaded from elsewhere, and what follows from it: when something new was
 * listed, the next index is published (the same upload run that backs up new photos does it).
 */
@Singleton
class NewUploadsLook @Inject constructor(
    private val finder: Lazy<NewUploadsFinder>,
    private val scheduler: BackupScheduler,
) {
    suspend fun once(force: Boolean = false): UploadsCheck? = try {
        finder.get().check(force).also { result ->
            if (result is UploadsCheck.Looked && result.imported > 0) scheduler.upload(userInitiated = false)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // A background look must never end the app.
        SafeLog.warn("Look for new uploads failed", e)
        null
    }
}

/** The look while the app is closed, at the interval chosen in Settings. Only runs where closed-app backup is allowed. */
@HiltWorker
class NewUploadsWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted parameters: WorkerParameters,
    private val look: NewUploadsLook,
) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        look.once()
        // A look that could not happen is simply made again at the next time.
        return Result.success()
    }
}

/**
 * Keeps the look going at the times chosen in Settings: while the app is on screen (default every 15
 * seconds), and (if allowed) while it is closed (default hourly). A changed time takes effect at once.
 */
@Singleton
class NewUploadsScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: SettingsStore,
    private val visibility: AppVisibility,
    private val look: NewUploadsLook,
    @ApplicationScope private val scope: CoroutineScope,
) {
    fun start() {
        // On screen: a look a moment after the app opens, then at the chosen interval while it stays open.
        // A look with nothing new costs one page of the chat, so this is cheap.
        scope.launch {
            // The interval to use, or null when no look is wanted; a change restarts the wait.
            settings.settings.map { if (it.looksWhileOpen) it.openLookMs else null }.distinctUntilChanged()
                .combine(visibility.visible) { every, visible -> every.takeIf { visible } }
                .distinctUntilChanged()
                .collectLatest { every ->
                    if (every == null) return@collectLatest
                    delay(OPEN_DELAY_MS)
                    while (true) {
                        look.once()
                        delay(every)
                    }
                }
        }
        // Closed: a periodic job, scheduled exactly while it is wanted and re-timed when the choice changes.
        scope.launch {
            settings.settings.map { if (it.looksWhileClosed) it.closedLookMinutes else null }.distinctUntilChanged()
                .collect { minutes ->
                    val work = WorkManager.getInstance(context)
                    if (minutes != null) {
                        work.enqueueUniquePeriodicWork(
                            // UPDATE: an existing schedule (an older version's, or the previous choice) becomes this one.
                            NAME, ExistingPeriodicWorkPolicy.UPDATE,
                            PeriodicWorkRequestBuilder<NewUploadsWorker>(minutes, TimeUnit.MINUTES)
                                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                                .build(),
                        )
                    } else {
                        work.cancelUniqueWork(NAME)
                    }
                }
        }
    }

    companion object {
        private const val NAME = "new-uploads"

        /** Let the screen settle before the first look after the app opens. */
        const val OPEN_DELAY_MS = 3_000L

        /** The default for how often the open app asks for a look (the PC window looks every 20 seconds too). */
        const val WHILE_OPEN_MS = 15_000L
    }
}

/** Milliseconds between looks while the app is open, kept within what [LookTiming.OPEN] allows. */
val AppSettings.openLookMs: Long get() = LookTiming.clamp(uploadsLookOpenSeconds, LookTiming.OPEN) * 1_000L

/** Minutes between looks while the app is closed, kept within what [LookTiming.CLOSED] allows. */
val AppSettings.closedLookMinutes: Long get() = LookTiming.clamp(uploadsLookClosedSeconds, LookTiming.CLOSED) / 60

/** The look is wanted while the app is open: the switch is on and a backup exists. */
val AppSettings.looksWhileOpen: Boolean get() = findNewUploads && cloudBackupEnabled

/** The look is also wanted with the app closed, when the user lets backup run then. */
val AppSettings.looksWhileClosed: Boolean get() = looksWhileOpen && backupWhileClosed
