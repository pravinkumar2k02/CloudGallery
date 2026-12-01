package app.ptgallery.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.model.LocalAvailability
import app.ptgallery.common.model.MediaKind
import app.ptgallery.common.model.RemoteAvailability
import app.ptgallery.common.model.WaitReason
import app.ptgallery.common.recovery.RecoveryCategory
import app.ptgallery.common.recovery.RecoveryNote

enum class MediaOrigin { MEDIA_STORE, PHOTO_PICKER }

@Entity(
    tableName = "local_media",
    indices = [Index("bucketId"), Index("takenAtMs"), Index("backupObjectId"), Index("contentSha256")],
)
data class LocalMediaEntity(
    /** "ms:<volume>:<id>" or "pick:<sha256 of uri>": stable across scans and renames. */
    @PrimaryKey val mediaKey: String,
    val uri: String,
    val mediaStoreId: Long,
    val volumeName: String,
    val origin: MediaOrigin,
    val kind: MediaKind,
    val displayName: String,
    val mimeType: String,
    /** -1 when neither MediaStore nor the file itself reports a size. */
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
    val systemFavorite: Boolean,
    val appFavorite: Boolean = false,
    val excluded: Boolean = false,
    val availability: LocalAvailability = LocalAvailability.AVAILABLE,
    val contentSha256: String? = null,
    /** ChangeStamp the hash belongs to; a different stamp means "hash again". */
    val fingerprintStamp: String? = null,
    val status: BackupStatus = BackupStatus.DISCOVERED,
    val backupObjectId: String? = null,
    /** Id of the face model that last analysed this item. */
    val faceModelId: String? = null,
    @ColumnInfo(defaultValue = "0") val seenInScan: Long = 0,
    /**
     * It was skipped for its size, now fits and hasn't been queued since, so "Re-evaluate
     * skipped files" still covers it. Any later status change clears this.
     */
    @ColumnInfo(defaultValue = "0") val sizeSkipLifted: Boolean = false,
) {
    val favorite: Boolean get() = appFavorite || systemFavorite
}

@Entity(tableName = "albums")
data class AlbumEntity(
    @PrimaryKey val bucketId: String,
    val name: String,
    val relativePath: String,
    val itemCount: Int,
    val coverUri: String,
    val latestTakenMs: Long,
)

/** The upload lifecycle of one backup version. Whether Telegram still has it is separate. */
enum class ObjectState { PENDING, COMPLETE, DELETE_PENDING }

@Entity(tableName = "backup_objects", indices = [Index("mediaKey"), Index("plaintextSha256")])
data class BackupObjectEntity(
    @PrimaryKey val objectId: String,
    val vaultId: String,
    /** Null for objects known only from the remote catalog; never cascades from local media. */
    val mediaKey: String?,
    val version: Int,
    val previousObjectId: String?,
    val kind: MediaKind,
    val plaintextSize: Long,
    val plaintextSha256: String,
    val chunkSize: Int,
    val partPlaintextSize: Long,
    val partCount: Int,
    /** Comma separated SHA-256 per part; empty for restored entries. */
    val segmentSha256: String,
    val chatId: Long,
    /** JSON MediaMetadata. Protected by the encrypted database. */
    val metadataJson: String,
    val state: ObjectState,
    val createdAtMs: Long,
    val completedAtMs: Long?,
    @ColumnInfo(defaultValue = "'UNKNOWN'")
    val remoteAvailability: RemoteAvailability = RemoteAvailability.UNKNOWN,
    @ColumnInfo(defaultValue = "0") val remoteCheckedAtMs: Long = 0,
)

enum class PartState {
    /** Encrypted; its hash is recorded so an upload that survived process death can be adopted. */
    PREPARED,

    /** Telegram's server confirmed the message and its reference is stored. */
    CONFIRMED,
    MISSING,
}

@Entity(
    tableName = "remote_files",
    primaryKeys = ["objectId", "partIndex"],
    foreignKeys = [
        ForeignKey(
            entity = BackupObjectEntity::class,
            parentColumns = ["objectId"],
            childColumns = ["objectId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["chatId", "messageId"])],
)
data class RemoteFileEntity(
    val objectId: String,
    val partIndex: Int,
    val chatId: Long,
    val messageId: Long,
    val remoteFileId: String,
    val uniqueId: String,
    val fileName: String,
    val ciphertextSize: Long,
    val ciphertextSha256: String,
    val state: PartState,
    val uploadedAtMs: Long,
)

@Entity(tableName = "upload_queue", indices = [Index("status"), Index("nextAttemptAtMs")])
data class UploadQueueEntity(
    @PrimaryKey val mediaKey: String,
    val status: BackupStatus,
    val userInitiated: Boolean,
    val enqueuedAtMs: Long,
    val updatedAtMs: Long,
    val attemptCount: Int = 0,
    val nextAttemptAtMs: Long = 0,
    val waitReason: WaitReason? = null,
    val errorCode: String? = null,
    val objectId: String? = null,
    val bytesTotal: Long = 0,
    val bytesDone: Long = 0,
)

@Entity(tableName = "encrypted_catalogs", indices = [Index(value = ["vaultId", "sequence"])])
data class EncryptedCatalogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val vaultId: String,
    val sequence: Long,
    val chatId: Long,
    val messageId: Long,
    val remoteFileId: String,
    val uniqueId: String,
    val fileName: String,
    val sizeBytes: Long,
    val ciphertextSha256: String,
    val objectCount: Int,
    val createdAtMs: Long,
)

@Entity(tableName = "person_clusters")
data class PersonClusterEntity(
    @PrimaryKey(autoGenerate = true) val personId: Long = 0,
    val name: String? = null,
    val hidden: Boolean = false,
    val createdAtMs: Long,
)

@Entity(tableName = "face_embeddings", indices = [Index("mediaKey")])
data class FaceEmbeddingEntity(
    @PrimaryKey(autoGenerate = true) val faceId: Long = 0,
    val mediaKey: String,
    /** Always -1: only still images are analysed. Older video rows (>= 0) are deleted. */
    val frameTimeMs: Long,
    /** Bounding box as fractions of the upright frame. */
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val quality: Float,
    /** Little-endian float32 vector. Protected by the encrypted database. */
    val embedding: ByteArray,
    val modelId: String,
) {
    override fun equals(other: Any?): Boolean = other is FaceEmbeddingEntity && other.faceId == faceId
    override fun hashCode(): Int = faceId.hashCode()
}

@Entity(
    tableName = "media_face_cross_ref",
    foreignKeys = [
        ForeignKey(
            entity = FaceEmbeddingEntity::class,
            parentColumns = ["faceId"],
            childColumns = ["faceId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("mediaKey"), Index("personId")],
)
data class MediaFaceCrossRef(
    @PrimaryKey val faceId: Long,
    val mediaKey: String,
    val personId: Long?,
    val userAssigned: Boolean = false,
)

@Entity(tableName = "face_rejections", primaryKeys = ["faceId", "personId"])
data class FaceRejectionEntity(val faceId: Long, val personId: Long)

/** Groups that lost video faces and need recalculating. Added in schema version 3. */
@Entity(tableName = "face_recluster_pending")
data class FaceReclusterEntity(@PrimaryKey val personId: Long)

enum class EventType {
    BACKUP_STARTED, ITEM_BACKED_UP, ITEM_LINKED, ITEM_FAILED, ITEM_WAITING, FLOOD_WAIT, CATALOG_UPLOADED,
    BACKUP_DELETED, REMOTE_MISSING, RESTORE_COMPLETED, RESTORE_FAILED, EXPORTED, CATALOG_REBUILT, VERIFICATION_FAILED,
    ITEM_SKIPPED_SIZE, SYNC_COMPLETED, RECOVERY_COMPLETED, RECOVERY_CANCELLED, STALE_ENTRY_REMOVED,
}

/** History and diagnostics. By construction holds no names, paths, numbers or secrets. */
@Entity(tableName = "backup_events", indices = [Index("atMs")])
data class BackupEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val atMs: Long,
    val type: EventType,
    val objectId: String? = null,
    val code: String? = null,
    val bytes: Long = 0,
    val onMobile: Boolean = false,
)

enum class RestoreStatus { QUEUED, DOWNLOADING, VERIFYING, DECRYPTING, READY, EXPORTED, SKIPPED_DUPLICATE, FAILED }

@Entity(tableName = "restore_jobs", indices = [Index("status")])
data class RestoreJobEntity(
    @PrimaryKey val objectId: String,
    val status: RestoreStatus,
    val bytesDone: Long = 0,
    val bytesTotal: Long = 0,
    val errorCode: String? = null,
    /** Decrypted file inside app-private cache storage. */
    val previewPath: String? = null,
    val exportedUri: String? = null,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    /** Set by "Restore to device": export to the gallery with this duplicate policy once ready. */
    val exportPolicy: String? = null,
    @ColumnInfo(defaultValue = "0") val removeLocation: Boolean = false,
)

/** Deletions that must propagate into future catalogs. Added in schema version 2. */
@Entity(tableName = "tombstones")
data class TombstoneEntity(
    @PrimaryKey val objectId: String,
    val deletedAtMs: Long,
)

/** Person labels read from a decrypted remote catalog, for browsing a backup. Added in schema version 2. */
@Entity(tableName = "restored_people", primaryKeys = ["name", "objectId"])
data class RestoredPersonEntity(val name: String, val objectId: String)

/**
 * A backed-up album with a stable id that doesn't depend on this device's folder ids. Its name
 * is protected by the encrypted database and the encrypted catalog. Added in schema version 3.
 */
@Entity(tableName = "backup_albums", indices = [Index("originalLocalBucketId")])
data class BackupAlbumEntity(
    @PrimaryKey val backupAlbumId: String,
    val displayName: String,
    val relativePath: String,
    /** This device's MediaStore folder that feeds the album, if any. */
    val originalLocalBucketId: String?,
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

@Entity(
    tableName = "backup_album_media",
    primaryKeys = ["backupAlbumId", "backupObjectId"],
    foreignKeys = [
        ForeignKey(
            entity = BackupAlbumEntity::class,
            parentColumns = ["backupAlbumId"],
            childColumns = ["backupAlbumId"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = BackupObjectEntity::class,
            parentColumns = ["objectId"],
            childColumns = ["backupObjectId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("backupObjectId")],
)
data class BackupAlbumMediaCrossRef(val backupAlbumId: String, val backupObjectId: String)

/** The two long-running Telegram reads; each has at most one run at a time. */
enum class RemoteTaskKind { SYNC, RECOVERY }

enum class RemoteTaskStatus {
    QUEUED,
    RUNNING,
    WAITING_NETWORK,
    WAITING_TELEGRAM,
    NEEDS_SIGN_IN,
    NEEDS_SECRET,
    WRONG_SECRET,
    COMPLETED,
    CANCELLED,
    FAILED;

    val isActive: Boolean get() = this == QUEUED || this == RUNNING || this == WAITING_NETWORK || this == WAITING_TELEGRAM
    val isFinished: Boolean get() = this == COMPLETED || this == CANCELLED || this == FAILED
}

enum class RemoteTaskPhase { CONNECT, LOCAL_SCAN, LIST, CATALOG, DISCOVER, VERIFY, PREVIEWS, CLASSIFY, DONE }

/** Resumable progress of a sync or recovery scan: the checkpoint. Added in schema version 3. */
@Entity(tableName = "remote_tasks")
data class RemoteTaskEntity(
    @PrimaryKey val kind: RemoteTaskKind,
    val runId: String,
    val status: RemoteTaskStatus,
    val phase: RemoteTaskPhase,
    /** Chats to read, comma separated, fixed when listing starts. */
    val chatIds: String = "",
    val chatIndex: Int = 0,
    /** Telegram's paging cursor within the current chat. */
    val cursor: Long = 0,
    val pagesRead: Int = 0,
    /** The last item finished in the current phase, in a stable order. */
    val lastKey: String = "",
    val processed: Int = 0,
    val total: Int = 0,
    val failures: Int = 0,
    val errorCode: String? = null,
    /** The user agreed to use a connection the network settings would otherwise rule out. */
    val allowOnce: Boolean = false,
    val cancelRequested: Boolean = false,
    /** JSON counts, shown when the run ends. */
    val summary: String = "",
    val startedAtMs: Long,
    val updatedAtMs: Long,
    val finishedAtMs: Long? = null,
)

/** The app's documents found while listing, kept so that a resumed run doesn't list again. */
@Entity(tableName = "remote_inventory", primaryKeys = ["runId", "chatId", "messageId"])
data class RemoteInventoryEntity(
    val runId: String,
    val chatId: Long,
    val messageId: Long,
    val remoteFileId: String,
    val uniqueId: String,
    val fileName: String,
    val sizeBytes: Long,
    val dateSeconds: Long,
)

/** One recovery-scan result. Written only once the item has actually been checked. */
@Entity(tableName = "recovery_items", primaryKeys = ["runId", "itemKey"], indices = [Index(value = ["runId", "category"])])
data class RecoveryItemEntity(
    val runId: String,
    /** "o:<objectId>" for a backup, "m:<mediaKey>" for a file without one. */
    val itemKey: String,
    val category: RecoveryCategory,
    val note: RecoveryNote,
    val objectId: String?,
    val mediaKey: String?,
    val sizeBytes: Long,
    val takenAtMs: Long,
    val createdAtMs: Long,
    /** What the user already did with it, if anything (a [RecoveryActionState] name). */
    val actionState: String? = null,
)

enum class RecoveryActionState { RESTORE_QUEUED, BACKUP_QUEUED, REMOVED }

enum class PreviewStatus {
    QUEUED,
    DOWNLOADING,
    DECRYPTING,
    READY,

    /** The Telegram message holding the backup no longer exists. */
    UNAVAILABLE,
    WRONG_KEY,
    CORRUPTED,

    /** Made before thumbnails were embedded: a preview needs the whole file, on request. */
    NEEDS_DOWNLOAD,
    WAITING_NETWORK,

    /** Failed for a temporary reason; the user can retry. */
    FAILED,
}

/** Thumbnail downloads for items without a usable local copy. Added in schema version 3. */
@Entity(tableName = "preview_jobs", indices = [Index("status")])
data class PreviewJobEntity(
    @PrimaryKey val objectId: String,
    val status: PreviewStatus,
    val errorCode: String? = null,
    /** The user asked for it, which permits downloading a whole file if that's what it takes. */
    val explicit: Boolean = false,
    val attempts: Int = 0,
    val updatedAtMs: Long,
)
