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

/** The look while the app is closed, about once an hour. Only runs where closed-app backup is allowed. */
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

/** Keeps the look going: every few seconds while the app is on screen, and (if allowed) hourly while it is closed. */
@Singleton
class NewUploadsScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: SettingsStore,
    private val visibility: AppVisibility,
    private val look: NewUploadsLook,
    @ApplicationScope private val scope: CoroutineScope,
) {
    fun start() {
        // On screen: a look a moment after the app opens, then every few seconds while it stays open.
        // A look with nothing new costs one page of the chat, so this is cheap.
        scope.launch {
            settings.settings.map { it.looksWhileOpen }.distinctUntilChanged()
                .combine(visibility.visible) { on, visible -> on && visible }
                .distinctUntilChanged()
                .collectLatest { watching ->
                    if (!watching) return@collectLatest
                    delay(OPEN_DELAY_MS)
                    while (true) {
                        look.once()
                        delay(WHILE_OPEN_MS)
                    }
                }
        }
        // Closed: a periodic job, scheduled exactly while it is wanted.
        scope.launch {
            settings.settings.map { it.looksWhileClosed }.distinctUntilChanged().collect { wanted ->
                val work = WorkManager.getInstance(context)
                if (wanted) {
                    work.enqueueUniquePeriodicWork(
                        // UPDATE: phones that already have the older, slower schedule move to this one.
                        NAME, ExistingPeriodicWorkPolicy.UPDATE,
                        PeriodicWorkRequestBuilder<NewUploadsWorker>(CLOSED_HOURS, TimeUnit.HOURS)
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
        private const val CLOSED_HOURS = 1L

        /** Let the screen settle before the first look after the app opens. */
        const val OPEN_DELAY_MS = 3_000L

        /**
         * How often the open app asks for a look, so a file sent from the PC shows up within about
         * this long (the PC window looks every 20 seconds too). Not shorter than the finder's own gap.
         */
        const val WHILE_OPEN_MS = 15_000L
    }
}

/** The look is wanted while the app is open: the switch is on and a backup exists. */
val AppSettings.looksWhileOpen: Boolean get() = findNewUploads && cloudBackupEnabled

/** The look is also wanted with the app closed, when the user lets backup run then. */
val AppSettings.looksWhileClosed: Boolean get() = looksWhileOpen && backupWhileClosed
