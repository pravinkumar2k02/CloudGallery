package app.ptgallery.backup

import app.ptgallery.common.io.toHex
import app.ptgallery.common.model.LocalAvailability
import app.ptgallery.crypto.PtgFormat
import app.ptgallery.crypto.RandomSource
import app.ptgallery.crypto.SecureRandomSource
import app.ptgallery.data.db.BackupAlbumEntity
import app.ptgallery.data.db.BackupAlbumMediaCrossRef
import app.ptgallery.data.db.LocalMediaEntity
import app.ptgallery.data.db.PtgDatabase

/** An item whose folder changed on this phone since the last scan. */
data class FolderMove(val fromBucketId: String, val item: LocalMediaEntity)

/**
 * Albums in the backup. Their ids are random and permanent: they don't depend on this phone's
 * folder ids, so they survive renames, deletion on the phone and restores on other devices.
 * Every function must run inside a database transaction.
 */
class BackupAlbums(
    private val database: PtgDatabase,
    private val clock: () -> Long,
    private val random: RandomSource = SecureRandomSource,
) {
    private val albums get() = database.backupAlbums()

    /** The album a local item's folder feeds, creating it if needed. */
    suspend fun albumFor(item: LocalMediaEntity): BackupAlbumEntity {
        val now = clock()
        albums.forBucket(item.bucketId)?.let { existing ->
            if (existing.displayName == item.bucketName && existing.relativePath == item.relativePath) return existing
            val renamed = existing.copy(displayName = item.bucketName, relativePath = item.relativePath, updatedAtMs = now)
            albums.upsert(renamed)
            return renamed
        }
        // An album imported from the backup for the same folder is continued, not duplicated.
        albums.importedMatching(item.relativePath, item.bucketName)?.let { imported ->
            val claimed = imported.copy(originalLocalBucketId = item.bucketId, updatedAtMs = now)
            albums.upsert(claimed)
            return claimed
        }
        val created = BackupAlbumEntity(
            backupAlbumId = random.nextBytes(PtgFormat.ID_BYTES).toHex(),
            displayName = item.bucketName,
            relativePath = item.relativePath,
            originalLocalBucketId = item.bucketId,
            createdAtMs = now,
            updatedAtMs = now,
        )
        albums.upsert(created)
        return created
    }

    /**
     * Adds a backup to the album of the folder it was backed up from. It may be in several.
     *
     * @return true if it wasn't in that album before.
     */
    suspend fun link(item: LocalMediaEntity, objectId: String): Boolean =
        albums.link(listOf(BackupAlbumMediaCrossRef(albumFor(item).backupAlbumId, objectId))).any { it != -1L }

    /**
     * Follows files moved between folders on this phone. A folder renamed as a whole keeps its
     * album and id. Deleting a file never changes album membership.
     */
    suspend fun follow(moves: List<FolderMove>) {
        for ((route, group) in moves.groupBy { it.fromBucketId to it.item.bucketId }) {
            val (from, to) = route
            val source = albums.forBucket(from)
            val emptied = database.localMedia().snapshot()
                .none { it.bucketId == from && it.availability == LocalAvailability.AVAILABLE }
            if (source != null && emptied && albums.forBucket(to) == null) {
                val sample = group.first().item
                albums.upsert(
                    source.copy(
                        displayName = sample.bucketName, relativePath = sample.relativePath,
                        originalLocalBucketId = to, updatedAtMs = clock(),
                    ),
                )
            }
            for (move in group) {
                val objectId = move.item.backupObjectId ?: continue
                val previous = albums.forBucket(from)
                val otherCopyThere = database.localMedia().linkedTo(objectId).any {
                    it.mediaKey != move.item.mediaKey && it.bucketId == from &&
                        it.availability == LocalAvailability.AVAILABLE
                }
                if (previous != null && !otherCopyThere) albums.unlink(previous.backupAlbumId, listOf(objectId))
                link(move.item, objectId)
            }
        }
    }
}
