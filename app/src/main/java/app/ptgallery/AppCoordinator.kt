package app.ptgallery

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import app.ptgallery.backup.BackupEngine
import app.ptgallery.backup.BackupMaintenance
import app.ptgallery.backup.BackupRepository
import app.ptgallery.backup.work.BackupScheduler
import app.ptgallery.common.backup.NetworkDecision
import app.ptgallery.common.backup.NetworkPolicyEvaluator
import app.ptgallery.common.backup.NetworkSnapshot
import app.ptgallery.common.backup.UploadContext
import app.ptgallery.common.error.AppException
import app.ptgallery.common.telegram.GatewayNetwork
import app.ptgallery.common.telegram.TelegramGateway
import app.ptgallery.core.AppVisibility
import app.ptgallery.core.SafeLog
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.media.MediaAccess
import app.ptgallery.data.media.MediaScanner
import app.ptgallery.data.media.MediaSource
import app.ptgallery.data.network.NetworkLeases
import app.ptgallery.data.network.NetworkStatusProvider
import app.ptgallery.data.network.toGatewayNetwork
import app.ptgallery.data.settings.AppSettings
import app.ptgallery.data.settings.CheckInterval
import app.ptgallery.data.settings.SettingsStore
import app.ptgallery.faces.FaceIndexer
import app.ptgallery.preview.PreviewLoader
import app.ptgallery.restore.RestoreEngine
import dagger.Lazy
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * App-wide reactions while the process is alive: scheduling backups when they become
 * eligible, keeping Telegram off networks the policy forbids, and tracking media changes.
 * Heavy dependencies are lazy so that application start-up does no disk or key work.
 */
class AppCoordinator(
    private val context: Context,
    private val scope: CoroutineScope,
    private val settings: SettingsStore,
    private val network: NetworkStatusProvider,
    private val media: MediaSource,
    private val scheduler: BackupScheduler,
    private val gateway: Lazy<TelegramGateway>,
    private val engine: Lazy<BackupEngine>,
    private val database: Lazy<PtgDatabase>,
    private val repository: Lazy<BackupRepository>,
    private val scanner: Lazy<MediaScanner>,
    private val maintenance: Lazy<BackupMaintenance>,
    private val restore: Lazy<RestoreEngine>,
    private val leases: NetworkLeases,
    private val faces: Lazy<FaceIndexer>,
    private val previews: Lazy<PreviewLoader>,
    private val visibility: AppVisibility,
) {
    private val foreground = visibility.visible
    private val mediaChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private var observing = false

    private val failures = CoroutineExceptionHandler { _, error -> SafeLog.warn("Background task failed", error) }

    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            mediaChanged.tryEmit(Unit)
        }
    }

    @OptIn(FlowPreview::class)
    fun start() {
        scope.launch(failures) { restore.get().removeStalePlaintext() }
        // Idempotent: face data left wrong by older versions is put right.
        scope.launch(failures) {
            faces.get().repair()
            faces.get().removeNonStillFaces()
        }
        // What runs while the app is closed: the timed check, and the wait for new photos unless
        // the user chose to look only on a timer.
        scope.launch(failures) {
            settings.settings.map { it.wakesOnChange to it.timedCheckMinutes }
                .distinctUntilChanged()
                .collect { (watch, minutes) ->
                    scheduler.setPeriodic(minutes)
                    if (watch) scheduler.watchForNewMedia() else scheduler.stopWatchingMedia()
                }
        }
        // Looks once on every start. After the app is swiped away, WorkManager takes it to have
        // been force-stopped and drops the very job that woke it for a new photo.
        scope.launch(failures) {
            val current = settings.current()
            if ((current.cloudBackupEnabled && current.backupWhileClosed) || current.facesWhileClosed) scheduler.scan()
        }

        // Telegram is taken offline in the background unless uploads are allowed or work the user
        // started (sync, recovery scan, downloads, previews) holds a network lease.
        scope.launch(failures) {
            combine(
                network.changes, settings.settings, foreground, engine.get().isRunning, leases.active,
            ) { snapshot, current, visible, busy, held ->
                if (busy) null else targetNetwork(snapshot, current, visible, held)
            }.distinctUntilChanged().collect { target -> target?.let { gateway.get().setNetwork(it) } }
        }

        // Connections left on a previous network would otherwise linger until they time out.
        scope.launch(failures) {
            network.switches.collect {
                if (!engine.get().isRunning.value) {
                    gateway.get().reconnect(
                        targetNetwork(network.current(), settings.current(), foreground.value, leases.active.value),
                    )
                }
            }
        }

        // Wake the queue as soon as the network or the settings allow uploading again.
        scope.launch(failures) {
            combine(network.changes, settings.settings, foreground) { snapshot, current, visible ->
                val decision = NetworkPolicyEvaluator.evaluate(
                    snapshot, current.networkPolicy, UploadContext(false, 0, 0, 0),
                )
                // Any change to the policy re-evaluates, not only a change of verdict.
                Triple(
                    current.cloudBackupEnabled && !current.queuePaused && decision is NetworkDecision.Allowed &&
                        (visible || current.backupWhileClosed),
                    current.networkPolicy,
                    current.conditions,
                )
            }.distinctUntilChanged().debounce(1_500).collect { (eligible, _, _) ->
                if (eligible && database.get().queue().runnableCount() > 0) scheduler.upload(userInitiated = false)
            }
        }

        scope.launch(failures) {
            gateway.get().remoteDeletions.collect { (chat, message) -> maintenance.get().onRemoteDeleted(chat, message) }
        }
        // The app's own listener lives as long as its process does, which can be long after the
        // screen closes. Left running, it would look at every change and defeat a chosen interval.
        scope.launch(failures) {
            mediaChanged.debounce(2_000).collect {
                if (foreground.value || settings.current().checkInterval == CheckInterval.IMMEDIATE) refreshLibrary()
            }
        }
    }

    fun onForeground() {
        visibility.set(true)
        scope.launch(failures) {
            // The fake never touches the network and remembers its own session across restarts.
            if (gateway.get().isFake || settings.current().telegramWasAuthorized) gateway.get().start()
            refreshLibrary()
            if (database.get().previews().pendingCount() > 0) scheduler.previews()
        }
    }

    fun onBackground() {
        visibility.set(false)
    }

    /** Scans if permitted, queues new items, and starts the upload chain. */
    suspend fun refreshLibrary() {
        if (media.access() == MediaAccess.NONE) return
        observeMedia()
        try {
            scanner.get().scan()
        } catch (e: AppException) {
            SafeLog.warn("Media scan failed: ${e.error.code}")
            return
        }
        // While originals are still here, so deleting one later shows its backup at once.
        scope.launch(failures) { previews.get().keepFromDevice() }
        val current = settings.current()
        if (current.cloudBackupEnabled && current.autoBackupNewMedia && repository.get().enqueueEligible() > 0) {
            scheduler.upload(userInitiated = false)
        }
        if (current.facesWhileClosed || (current.faceGroupingEnabled && foreground.value)) {
            scheduler.faceIndex(current.faceIndexChargingOnly, current.faceIndexNeedsIdle)
        }
    }

    private fun observeMedia() {
        if (observing) return
        observing = true
        context.contentResolver.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, observer)
        context.contentResolver.registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, observer)
    }

    companion object {
        /**
         * Which network the Telegram client may use: the current one while the app is on screen,
         * while automatic uploads are allowed, or while a lease permits it; otherwise none.
         */
        fun targetNetwork(
            snapshot: NetworkSnapshot,
            current: AppSettings,
            visible: Boolean,
            held: List<NetworkLeases.Lease>,
        ): GatewayNetwork {
            val uploadsAllowed = NetworkPolicyEvaluator.evaluate(
                snapshot, current.networkPolicy, UploadContext(false, 0, current.mobileUsageBytes, 0),
            ) is NetworkDecision.Allowed
            val allowed = visible || (uploadsAllowed && current.backupWhileClosed) ||
                NetworkLeases.permit(held, snapshot, current.networkPolicy)
            return if (allowed) snapshot.toGatewayNetwork() else GatewayNetwork.NONE
        }
    }
}
