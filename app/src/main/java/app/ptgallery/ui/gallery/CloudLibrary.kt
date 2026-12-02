package app.ptgallery.ui.gallery

import android.net.Uri
import app.ptgallery.backup.metadata
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.model.LocalAvailability
import app.ptgallery.crypto.MediaMetadata
import app.ptgallery.data.db.BackupObjectEntity
import app.ptgallery.data.db.LocalMediaEntity
import app.ptgallery.data.db.MediaOrigin
import app.ptgallery.data.db.ObjectState
import app.ptgallery.data.db.PreviewStatus
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.settings.SettingsStore
import app.ptgallery.preview.ThumbnailStore
import app.ptgallery.ui.restore.DeviceCopies
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transform

private const val CLOUD_PREFIX = "cloud:"

/** A backup with no copy on this phone, shown among the phone's own photos and videos. */
val LocalMediaEntity.isCloudOnly: Boolean get() = mediaKey.startsWith(CLOUD_PREFIX)

/** The backup behind a [isCloudOnly] entry. */
val LocalMediaEntity.cloudObjectId: String? get() = if (isCloudOnly) mediaKey.removePrefix(CLOUD_PREFIX) else null

fun isCloudKey(key: String): Boolean = key.startsWith(CLOUD_PREFIX)

fun cloudObjectIdOf(key: String): String = key.removePrefix(CLOUD_PREFIX)

private const val SAME_MOMENT_MS = 2_000L
private const val UPDATE_GAP_MS = 200L

/**
 * The backups that nothing on this phone already stands for, one entry per distinct content, so
 * that showing them next to the phone's files never shows anything twice. They are never written
 * to the index of device media.
 *
 * Left out: backups Telegram can't provide, older versions replaced by a newer one, anything
 * with an identical or linked file on the phone, and files not yet hashed that match a backup
 * by size and by name or time taken.
 *
 * @param availability [LocalAvailability.DELETED] marks an item that was removed from this phone.
 * @param uri the cached thumbnail, or empty while there is none.
 */
fun cloudOnlyItems(
    backups: List<BackupObjectEntity>,
    media: List<LocalMediaEntity>,
    thumbnail: (String) -> String?,
    metadata: (BackupObjectEntity) -> MediaMetadata = { it.metadata() },
): List<LocalMediaEntity> {
    val usable = backups.filter { it.state == ObjectState.COMPLETE && it.remoteAvailability.isUsable }
    val replaced = usable.mapNotNullTo(HashSet()) { it.previousObjectId }
    val onPhone = media.filter { it.availability == LocalAvailability.AVAILABLE }
    val byKey = onPhone.associateBy { it.mediaKey }
    val linked = onPhone.mapNotNullTo(HashSet()) { it.backupObjectId }
    val unhashed = onPhone.filter { it.contentSha256 == null }.groupBy { it.sizeBytes }
    val devices = DeviceCopies(media)
    val shown = HashSet<Pair<String, Long>>()
    return usable
        .sortedWith(compareByDescending<BackupObjectEntity> { it.completedAtMs ?: it.createdAtMs }.thenBy { it.objectId })
        .mapNotNull { backup ->
            if (backup.objectId in replaced || backup.objectId in linked) return@mapNotNull null
            val (state, identical) = devices.of(backup)
            if (identical != null) return@mapNotNull null
            val stored = metadata(backup)
            // The file it was made from is still here, edited since.
            if (backup.mediaKey?.let(byKey::get)?.displayName == stored.displayName) return@mapNotNull null
            val probablyHere = unhashed[backup.plaintextSize].orEmpty().any {
                it.displayName == stored.displayName ||
                    stored.dateTakenMs > 0 && abs(it.takenAtMs - stored.dateTakenMs) <= SAME_MOMENT_MS
            }
            if (probablyHere || !shown.add(backup.plaintextSha256 to backup.plaintextSize)) return@mapNotNull null
            cloudItem(backup, stored, state, thumbnail(backup.objectId).orEmpty())
        }
}

private fun cloudItem(
    backup: BackupObjectEntity,
    metadata: MediaMetadata,
    availability: LocalAvailability,
    uri: String,
) = LocalMediaEntity(
    mediaKey = CLOUD_PREFIX + backup.objectId,
    uri = uri,
    mediaStoreId = 0,
    volumeName = "",
    origin = MediaOrigin.MEDIA_STORE,
    kind = backup.kind,
    displayName = metadata.displayName,
    mimeType = metadata.mimeType,
    sizeBytes = backup.plaintextSize,
    takenAtMs = metadata.dateTakenMs.takeIf { it > 0 } ?: backup.createdAtMs,
    dateAddedSec = backup.createdAtMs / 1000,
    dateModifiedSec = metadata.dateModifiedMs / 1000,
    generation = 0,
    width = metadata.width,
    height = metadata.height,
    durationMs = metadata.durationMs,
    bucketId = "",
    bucketName = metadata.albumName,
    relativePath = metadata.relativePath,
    systemFavorite = false,
    appFavorite = metadata.favorite,
    availability = availability,
    contentSha256 = backup.plaintextSha256,
    status = BackupStatus.BACKED_UP,
    backupObjectId = backup.objectId,
)

/** Keeps the cloud-only entries up to date. */
@Singleton
class CloudLibrary @Inject constructor(
    private val database: PtgDatabase,
    private val thumbnails: ThumbnailStore,
    private val settings: SettingsStore,
) {
    /** Reading the stored description of every backup again on each change would be wasteful. */
    private val described = ConcurrentHashMap<String, Pair<String, MediaMetadata>>()

    private fun describe(backup: BackupObjectEntity): MediaMetadata {
        described[backup.objectId]?.let { (json, metadata) -> if (json == backup.metadataJson) return metadata }
        return backup.metadata().also { described[backup.objectId] = backup.metadataJson to it }
    }

    /**
     * Empty while "require authentication to restore" is on: backups are then shown only on the
     * screens that ask for it.
     */
    fun observe(): Flow<List<LocalMediaEntity>> = combine(
        database.backup().observeComplete(),
        database.localMedia().observeAll(),
        database.previews().observeAll()
            .map { jobs -> jobs.filter { it.status == PreviewStatus.READY }.mapTo(HashSet()) { it.objectId } }
            .distinctUntilChanged(),
        settings.settings.map { it.requireAuthForRestore }.distinctUntilChanged(),
    ) { backups, media, _, guarded ->
        if (guarded || backups.isEmpty()) {
            emptyList()
        } else {
            val cached = thumbnails.present()
            cloudOnlyItems(backups, media, { id -> cached[id]?.let { Uri.fromFile(it).toString() } }, ::describe)
        }
    }.conflate()
        .transform {
            emit(it)
            // Thumbnails arrive in quick succession; the grid needn't be rebuilt for each one.
            delay(UPDATE_GAP_MS)
        }
        .distinctUntilChanged().flowOn(Dispatchers.IO)
}
