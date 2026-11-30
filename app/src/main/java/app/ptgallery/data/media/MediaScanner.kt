package app.ptgallery.data.media

import androidx.room.withTransaction
import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.data.db.AlbumEntity
import app.ptgallery.data.db.Availability
import app.ptgallery.data.db.LocalMediaEntity
import app.ptgallery.data.db.MediaOrigin
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.settings.SettingsStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class ScanResult(val added: Int, val changed: Int, val removed: Int, val access: MediaAccess)

/** Reconciles the database with what the platform currently lets the app see. */
class MediaScanner(
    private val source: MediaSource,
    private val database: PtgDatabase,
    private val settings: SettingsStore,
    private val clock: () -> Long,
) {
    private val mutex = Mutex()

    suspend fun scan(): ScanResult = mutex.withLock {
        val access = source.access()
        if (access == MediaAccess.NONE) throw AppException(AppError.MediaPermissionRevoked)
        val scanned = source.scan()
        val mounted = source.mountedVolumes()
        val scanId = clock()
        var added = 0
        var changed = 0
        var removed = 0

        // Photo-picker grants are checked one by one, before the transaction because it is slow I/O.
        val pickedReadable = database.localMedia().snapshot()
            .filter { it.origin == MediaOrigin.PHOTO_PICKER && it.availability != Availability.REMOVED }
            .associate { it.mediaKey to (source.stamp(it.uri, it.origin) != null) }

        database.withTransaction {
            val media = database.localMedia()
            val existing = media.snapshot().associateBy { it.mediaKey }
            val upserts = ArrayList<LocalMediaEntity>()
            val seen = HashSet<String>(scanned.size)

            for (item in scanned) {
                seen += item.mediaKey
                val old = existing[item.mediaKey]
                if (old == null) {
                    added++
                    upserts += item.toEntity(scanId)
                } else {
                    val updated = old.updatedWith(item, scanId)
                    if (updated.contentMayHaveChanged(old)) changed++
                    if (updated != old.copy(seenInScan = scanId)) upserts += updated
                }
            }

            val missing = existing.values.filter {
                it.origin == MediaOrigin.MEDIA_STORE && it.mediaKey !in seen && it.availability == Availability.AVAILABLE
            }
            // With limited access, or an unmounted card, absence does not mean deletion.
            val (gone, hidden) = missing.partition { access == MediaAccess.FULL && it.volumeName in mounted }
            if (hidden.isNotEmpty()) {
                media.setAvailability(hidden.map { it.mediaKey }, Availability.INACCESSIBLE)
            }
            removed = gone.size
            retire(gone)

            upserts.chunked(BATCH).forEach { media.upsert(it) }
            upserts.filter { entity -> existing[entity.mediaKey]?.let { entity.contentMayHaveChanged(it) } == true }
                .map { it.mediaKey }.chunked(BATCH).forEach { database.queue().forgetDismissals(it) }
            for ((key, readable) in pickedReadable) {
                val availability = if (readable) Availability.AVAILABLE else Availability.INACCESSIBLE
                media.setAvailability(listOf(key), availability)
            }
            rebuildAlbums()
        }
        settings.update { it.copy(lastScanMs = scanId) }
        ScanResult(added, changed, removed, access)
    }

    /** Registers items chosen in the system photo picker (the caller persists the URI grant). */
    suspend fun addPicked(uris: List<String>): List<String> = mutex.withLock {
        val items = uris.mapNotNull { source.describePicked(it) }
        val now = clock()
        database.withTransaction {
            val media = database.localMedia()
            val old = media.getAll(items.map { it.mediaKey }).associateBy { it.mediaKey }
            media.upsert(items.map { old[it.mediaKey]?.updatedWith(it, now) ?: it.toEntity(now) })
            rebuildAlbums()
        }
        items.map { it.mediaKey }
    }

    private suspend fun retire(gone: List<LocalMediaEntity>) {
        if (gone.isEmpty()) return
        val keys = gone.map { it.mediaKey }
        keys.chunked(BATCH).forEach { database.faces().deleteForMedia(it) }
        keys.forEach { database.queue().delete(it) }
        // Rows with a backup are kept so identical content that reappears is not re-uploaded.
        val (withBackup, withoutBackup) = gone.partition { it.backupObjectId != null }
        withoutBackup.map { it.mediaKey }.chunked(BATCH).forEach { database.localMedia().delete(it) }
        withBackup.map { it.mediaKey }.chunked(BATCH)
            .forEach { database.localMedia().setAvailability(it, Availability.REMOVED) }
    }

    private suspend fun rebuildAlbums() {
        val albums = database.localMedia().snapshot()
            .filter { it.availability == Availability.AVAILABLE }
            .groupBy { it.bucketId }
            .map { (bucket, items) ->
                val cover = items.maxBy { it.takenAtMs }
                AlbumEntity(bucket, cover.bucketName, cover.relativePath, items.size, cover.uri, cover.takenAtMs)
            }
        database.albums().clear()
        database.albums().insert(albums)
    }

    private fun ScannedMedia.toEntity(scanId: Long) = LocalMediaEntity(
        mediaKey = mediaKey, uri = uri, mediaStoreId = mediaStoreId, volumeName = volumeName, origin = origin,
        kind = kind, displayName = displayName, mimeType = mimeType, sizeBytes = sizeBytes, takenAtMs = takenAtMs,
        dateAddedSec = dateAddedSec, dateModifiedSec = dateModifiedSec, generation = generation, width = width,
        height = height, durationMs = durationMs, bucketId = bucketId, bucketName = bucketName,
        relativePath = relativePath, systemFavorite = favorite, seenInScan = scanId,
    )

    private fun LocalMediaEntity.updatedWith(item: ScannedMedia, scanId: Long): LocalMediaEntity {
        val updated = copy(
            uri = item.uri, displayName = item.displayName, mimeType = item.mimeType, sizeBytes = item.sizeBytes,
            takenAtMs = item.takenAtMs, dateModifiedSec = item.dateModifiedSec, generation = item.generation,
            width = item.width, height = item.height, durationMs = item.durationMs, bucketId = item.bucketId,
            bucketName = item.bucketName, relativePath = item.relativePath, systemFavorite = item.favorite,
            availability = Availability.AVAILABLE, seenInScan = scanId,
        )
        if (!updated.contentMayHaveChanged(this)) return updated
        // Possibly edited: send it through hashing again. Identical bytes are not re-uploaded.
        val status = if (status == BackupStatus.BACKED_UP || status == BackupStatus.RESTORED) {
            BackupStatus.DISCOVERED
        } else {
            status
        }
        return updated.copy(status = status, faceModelId = null)
    }

    private fun LocalMediaEntity.contentMayHaveChanged(old: LocalMediaEntity) =
        sizeBytes != old.sizeBytes || dateModifiedSec != old.dateModifiedSec

    private companion object {
        const val BATCH = 500
    }
}
