package app.ptgallery.data.media

import androidx.room.withTransaction
import app.ptgallery.backup.BackupAlbums
import app.ptgallery.backup.FolderMove
import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.model.LocalAvailability
import app.ptgallery.data.db.AlbumEntity
import app.ptgallery.data.db.LocalMediaEntity
import app.ptgallery.data.db.MediaOrigin
import app.ptgallery.data.db.ObjectState
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.settings.SettingsStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class ScanResult(val added: Int, val changed: Int, val removed: Int, val access: MediaAccess)

/**
 * Reconciles the database with what the platform currently lets the app see. It only ever
 * changes the device side: backups, their remote references and their albums are never
 * removed because a local file went away.
 */
class MediaScanner(
    private val source: MediaSource,
    private val database: PtgDatabase,
    private val settings: SettingsStore,
    private val clock: () -> Long,
    private val albums: BackupAlbums = BackupAlbums(database, clock),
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
        var moved = false

        // Photo-picker grants are checked one by one, before the transaction because it is slow I/O.
        val pickedReadable = database.localMedia().snapshot()
            .filter { it.origin == MediaOrigin.PHOTO_PICKER && it.availability != LocalAvailability.DELETED }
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

            // Includes items that couldn't be seen before, so they're settled once they can be.
            val missing = existing.values.filter {
                it.origin == MediaOrigin.MEDIA_STORE && it.mediaKey !in seen && it.availability != LocalAvailability.DELETED
            }
            // With limited access, or an unmounted card, absence does not mean deletion.
            val (gone, hidden) = missing.partition { access == MediaAccess.FULL && it.volumeName in mounted }
            val unseen = if (access == MediaAccess.FULL) LocalAvailability.UNKNOWN else LocalAvailability.PERMISSION_LOST
            hidden.filter { it.availability != unseen }.map { it.mediaKey }.chunked(BATCH)
                .forEach { media.setAvailability(it, unseen) }
            removed = gone.size
            retire(gone)

            upserts.chunked(BATCH).forEach { media.upsert(it) }
            val moves = upserts.mapNotNull { entity ->
                val old = existing[entity.mediaKey] ?: return@mapNotNull null
                if (old.bucketId == entity.bucketId || !entity.status.hasRemoteCopy) null else FolderMove(old.bucketId, entity)
            }
            if (moves.isNotEmpty()) {
                albums.follow(moves)
                moved = true
            }
            upserts.filter { entity -> existing[entity.mediaKey]?.let { entity.contentMayHaveChanged(it) } == true }
                .map { it.mediaKey }.chunked(BATCH).forEach { database.queue().forgetDismissals(it) }
            for ((key, readable) in pickedReadable) {
                // Whether a picked item was deleted or its grant withdrawn can't be told apart.
                val availability = if (readable) LocalAvailability.AVAILABLE else LocalAvailability.UNKNOWN
                media.setAvailability(listOf(key), availability)
            }
            rebuildAlbums()
        }
        settings.update { it.copy(lastScanMs = scanId, catalogDirty = it.catalogDirty || (moved && it.cloudBackupEnabled)) }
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

    /** Files confirmed deleted from the device. Their backups stay exactly as they are. */
    private suspend fun retire(gone: List<LocalMediaEntity>) {
        if (gone.isEmpty()) return
        val keys = gone.map { it.mediaKey }
        keys.chunked(BATCH).forEach { database.faces().deleteForMedia(it) }
        for (key in keys) {
            database.queue().delete(key)
            // A half-finished upload can't be completed without the file; its parts are cleaned up.
            database.backup().objectsForMedia(key).filter { it.state == ObjectState.PENDING }
                .forEach { database.backup().setObjectState(it.objectId, ObjectState.DELETE_PENDING, null) }
        }
        // Rows with a backup are kept so identical content that reappears is not re-uploaded.
        val (withBackup, withoutBackup) = gone.partition { it.backupObjectId != null }
        withoutBackup.map { it.mediaKey }.chunked(BATCH).forEach { database.localMedia().delete(it) }
        withBackup.map { it.mediaKey }.chunked(BATCH)
            .forEach { database.localMedia().setAvailability(it, LocalAvailability.DELETED) }
    }

    private suspend fun rebuildAlbums() {
        val albums = database.localMedia().snapshot()
            .filter { it.availability == LocalAvailability.AVAILABLE }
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
            availability = LocalAvailability.AVAILABLE, seenInScan = scanId,
        )
        if (!updated.contentMayHaveChanged(this)) return updated
        // Possibly edited: send it through hashing and the size limit again. Identical bytes are
        // not re-uploaded.
        val reset = status == BackupStatus.BACKED_UP || status == BackupStatus.RESTORED || status.isSkipped
        return updated.copy(
            status = if (reset) BackupStatus.DISCOVERED else status,
            // A skipped file that was measured again is still one to re-evaluate.
            sizeSkipLifted = sizeSkipLifted || status.isSkipped,
            faceModelId = null,
        )
    }

    private fun LocalMediaEntity.contentMayHaveChanged(old: LocalMediaEntity) =
        sizeBytes != old.sizeBytes || dateModifiedSec != old.dateModifiedSec

    private companion object {
        const val BATCH = 500
    }
}
