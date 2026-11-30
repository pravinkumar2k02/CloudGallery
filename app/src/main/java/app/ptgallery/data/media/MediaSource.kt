package app.ptgallery.data.media

import app.ptgallery.common.backup.ChangeStamp
import app.ptgallery.common.model.MediaKind
import app.ptgallery.data.db.MediaOrigin
import java.io.InputStream

enum class MediaAccess {
    FULL,

    /** Only items the user selected (Android 14+), or only one of photos/videos. */
    PARTIAL,
    NONE,
}

data class ScannedMedia(
    val mediaKey: String,
    val uri: String,
    val mediaStoreId: Long,
    val volumeName: String,
    val origin: MediaOrigin,
    val kind: MediaKind,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val takenAtMs: Long,
    val dateAddedSec: Long,
    val dateModifiedSec: Long,
    val generation: Long,
    val width: Int,
    val height: Int,
    val durationMs: Long,
    val bucketId: String,
    val bucketName: String,
    val relativePath: String,
    val favorite: Boolean,
) {
    val stamp: ChangeStamp get() = ChangeStamp(sizeBytes, dateModifiedSec, generation)
}

/** [locationRedacted]: the platform removes location EXIF unless the original may be requested. */
class OpenedMedia(val stream: InputStream, val locationRedacted: Boolean) : AutoCloseable {
    override fun close() = stream.close()
}

/** Read access to device media, behind an interface so the pipeline can be tested with fakes. */
interface MediaSource {
    fun access(): MediaAccess

    /** Names of volumes currently mounted; items on other volumes are unavailable, not deleted. */
    fun mountedVolumes(): Set<String>

    suspend fun scan(): List<ScannedMedia>

    /** Current change stamp, or null if the item no longer exists or cannot be read. */
    suspend fun stamp(uri: String, origin: MediaOrigin): ChangeStamp?

    /** Describes an item returned by the system photo picker. */
    suspend fun describePicked(uri: String): ScannedMedia?

    /**
     * Opens original bytes positioned at [offset].
     *
     * @throws app.ptgallery.common.error.AppException MediaRemoved, MediaPermissionRevoked or MediaUnreadable.
     */
    fun open(uri: String, origin: MediaOrigin, offset: Long = 0): OpenedMedia
}
