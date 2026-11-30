package app.ptgallery.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.model.MediaKind
import app.ptgallery.common.model.WaitReason

enum class MediaOrigin { MEDIA_STORE, PHOTO_PICKER }

enum class Availability { AVAILABLE, REMOVED, INACCESSIBLE }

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
    val availability: Availability = Availability.AVAILABLE,
    val contentSha256: String? = null,
    /** ChangeStamp the hash belongs to; a different stamp means "hash again". */
    val fingerprintStamp: String? = null,
    val status: BackupStatus = BackupStatus.DISCOVERED,
    val backupObjectId: String? = null,
    /** Id of the face model that last analysed this item. */
    val faceModelId: String? = null,
    @ColumnInfo(defaultValue = "0") val seenInScan: Long = 0,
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

enum class ObjectState { PENDING, COMPLETE, DELETE_PENDING, REMOTE_MISSING }

@Entity(tableName = "backup_objects", indices = [Index("mediaKey"), Index("plaintextSha256")])
data class BackupObjectEntity(
    @PrimaryKey val objectId: String,
    val vaultId: String,
    /** Null for objects known only from the remote catalog. */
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
    /** -1 for still images; otherwise the sampled video frame position. */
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

enum class EventType {
    BACKUP_STARTED, ITEM_BACKED_UP, ITEM_LINKED, ITEM_FAILED, ITEM_WAITING, FLOOD_WAIT, CATALOG_UPLOADED,
    BACKUP_DELETED, REMOTE_MISSING, RESTORE_COMPLETED, RESTORE_FAILED, EXPORTED, CATALOG_REBUILT, VERIFICATION_FAILED,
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
    /** Decrypted file inside app-private storage. */
    val previewPath: String? = null,
    val exportedUri: String? = null,
    val createdAtMs: Long,
    val updatedAtMs: Long,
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
