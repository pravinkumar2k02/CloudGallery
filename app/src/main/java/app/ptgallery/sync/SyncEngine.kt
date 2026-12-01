package app.ptgallery.sync

import app.ptgallery.backup.BackupRepository
import app.ptgallery.backup.metadata
import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.common.model.LocalAvailability
import app.ptgallery.common.model.RemoteAvailability
import app.ptgallery.common.telegram.TelegramGateway
import app.ptgallery.data.db.PreviewStatus
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.db.RemoteTaskKind
import app.ptgallery.data.db.RemoteTaskPhase
import app.ptgallery.data.network.NetworkLeases
import app.ptgallery.data.network.NetworkStatusProvider
import app.ptgallery.data.settings.SettingsStore
import app.ptgallery.preview.PreviewLoader
import app.ptgallery.restore.RemoteCatalogService
import app.ptgallery.restore.RestoreEngine

/**
 * "Load from Telegram": brings this device's index fully up to date with the encrypted backup.
 * It imports every readable index with its albums, checks each backup against Telegram, and
 * fetches encrypted thumbnails for the newest items that aren't on this phone. Full photos and
 * videos are never downloaded here.
 */
class SyncEngine(
    database: PtgDatabase,
    repository: BackupRepository,
    gateway: TelegramGateway,
    catalogs: RemoteCatalogService,
    restore: RestoreEngine,
    network: NetworkStatusProvider,
    settings: SettingsStore,
    leases: NetworkLeases,
    secrets: PendingSecrets,
    private val previews: PreviewLoader,
    clock: () -> Long,
    authTimeoutMs: Long = 45_000,
) : RemoteTaskEngine(
    RemoteTaskKind.SYNC, database, repository, gateway, catalogs, restore, network, settings, leases, secrets, clock,
    authTimeoutMs,
) {
    override suspend fun Run.step(phase: RemoteTaskPhase): RemoteTaskPhase = when (phase) {
        RemoteTaskPhase.CONNECT -> {
            connect()
            RemoteTaskPhase.LIST
        }

        RemoteTaskPhase.LIST -> {
            list()
            RemoteTaskPhase.CATALOG
        }

        RemoteTaskPhase.CATALOG -> {
            importIndexes()
            RemoteTaskPhase.VERIFY
        }

        RemoteTaskPhase.VERIFY -> {
            verify()
            RemoteTaskPhase.PREVIEWS
        }

        RemoteTaskPhase.PREVIEWS -> {
            fetchPreviews()
            val usable = database.backup().completeObjects().count { it.remoteAvailability.isUsable }
            summarize { it.copy(backups = usable) }
            RemoteTaskPhase.DONE
        }

        // Phases only the recovery scan has.
        RemoteTaskPhase.LOCAL_SCAN, RemoteTaskPhase.DISCOVER, RemoteTaskPhase.CLASSIFY, RemoteTaskPhase.DONE ->
            RemoteTaskPhase.DONE
    }

    private suspend fun Run.importIndexes() {
        openCatalogs()
        val summary = summary()
        if (summary.catalogs > 0) return
        // Nothing could be read: say why, so the user knows what to do next.
        if (summary.locked > 0) throw AppException(keyError())
        throw AppException(if (summary.corruptedCatalogs > 0) AppError.CatalogCorrupted else AppError.CatalogNotFound)
    }

    private suspend fun Run.verify() {
        val inventory = inventory()
        val backups = database.backup().completeObjects().sortedBy { it.objectId }
        val done = task().lastKey
        update { task -> task.copy(total = backups.size, processed = backups.count { it.objectId <= done }) }
        for (backup in backups) {
            if (backup.objectId <= done) continue
            checkpoint()
            val result = reconcile(backup, inventory)
            summarize {
                it.copy(
                    checked = it.checked + 1,
                    missing = it.missing + if (result == RemoteAvailability.MISSING) 1 else 0,
                    corrupted = it.corrupted + if (result == RemoteAvailability.CORRUPTED) 1 else 0,
                )
            }
            update { it.copy(lastKey = backup.objectId, processed = it.processed + 1) }
        }
    }

    /** Thumbnails for the newest items that aren't on this phone; others load as they're shown. */
    private suspend fun Run.fetchPreviews() {
        // Vaults may have been opened by this run, so earlier failures are worth another try.
        database.previews().forgetRetriable()
        val local = database.localMedia().snapshot().filter { it.availability == LocalAvailability.AVAILABLE }
        val onDevice = local.mapNotNullTo(HashSet()) { it.backupObjectId }
        val hashes = local.mapNotNullTo(HashSet()) { it.contentSha256 }
        val wanted = database.backup().completeObjects()
            .filter {
                it.remoteAvailability == RemoteAvailability.AVAILABLE && it.objectId !in onDevice &&
                    it.plaintextSha256 !in hashes
            }
            .sortedByDescending { backup -> backup.metadata().dateTakenMs.takeIf { it > 0 } ?: backup.createdAtMs }
            .take(PREVIEW_LIMIT)
            .filter { previews.cached(it.objectId) == null }
        update { it.copy(total = wanted.size) }
        for (backup in wanted) {
            checkpoint()
            requireNetwork()
            val status = previews.load(backup.objectId, allowOnce = task().allowOnce, allowFullDownload = false)
            if (status == PreviewStatus.WAITING_NETWORK) throw AppException(AppError.NoInternet)
            if (status == PreviewStatus.READY) summarize { it.copy(previews = it.previews + 1) }
            update { it.copy(processed = it.processed + 1) }
        }
    }

    companion object {
        const val PREVIEW_LIMIT = 60
    }
}
