package app.ptgallery.backup

import app.ptgallery.common.backup.ContentFingerprint
import app.ptgallery.common.backup.KnownObject
import app.ptgallery.crypto.CatalogObject
import app.ptgallery.crypto.CatalogPart
import app.ptgallery.crypto.MediaMetadata
import app.ptgallery.data.db.BackupObjectEntity
import app.ptgallery.data.db.LocalMediaEntity
import app.ptgallery.data.db.ObjectState
import app.ptgallery.data.db.PartState
import app.ptgallery.data.db.RemoteFileEntity
import kotlinx.serialization.json.Json

private val codec = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

fun MediaMetadata.toJson(): String = codec.encodeToString(MediaMetadata.serializer(), this)

fun BackupObjectEntity.metadata(): MediaMetadata =
    runCatching { codec.decodeFromString(MediaMetadata.serializer(), metadataJson) }
        .getOrDefault(MediaMetadata("backup-item", "application/octet-stream"))

fun LocalMediaEntity.toMetadata(locationRedacted: Boolean, albumId: String = "") = MediaMetadata(
    displayName = displayName,
    mimeType = mimeType,
    relativePath = relativePath,
    albumName = bucketName,
    dateTakenMs = takenAtMs,
    dateModifiedMs = dateModifiedSec * 1000,
    width = width,
    height = height,
    durationMs = durationMs,
    favorite = favorite,
    locationMayBeRedacted = locationRedacted,
    albumId = albumId,
)

fun BackupObjectEntity.known() = KnownObject(objectId, ContentFingerprint(plaintextSize, plaintextSha256), version)

fun RemoteFileEntity.toCatalogPart() =
    CatalogPart(partIndex, chatId, messageId, remoteFileId, uniqueId, fileName, ciphertextSize, ciphertextSha256)

fun BackupObjectEntity.toCatalogObject(
    parts: List<RemoteFileEntity>,
    metadata: MediaMetadata = metadata(),
) = CatalogObject(
    objectId = objectId,
    version = version,
    previousObjectId = previousObjectId,
    kind = kind,
    plaintextSize = plaintextSize,
    plaintextSha256 = plaintextSha256,
    chunkSize = chunkSize,
    partPlaintextSize = partPlaintextSize,
    partCount = partCount,
    metadata = metadata,
    createdAtMs = createdAtMs,
    parts = parts.map { it.toCatalogPart() },
)

fun CatalogObject.toEntity(vaultId: String, mediaKey: String?, chatId: Long) = BackupObjectEntity(
    objectId = objectId,
    vaultId = vaultId,
    mediaKey = mediaKey,
    version = version,
    previousObjectId = previousObjectId,
    kind = kind,
    plaintextSize = plaintextSize,
    plaintextSha256 = plaintextSha256,
    chunkSize = chunkSize,
    partPlaintextSize = partPlaintextSize,
    partCount = partCount,
    segmentSha256 = "",
    chatId = chatId,
    metadataJson = metadata.toJson(),
    state = ObjectState.COMPLETE,
    createdAtMs = createdAtMs,
    completedAtMs = createdAtMs,
)

fun CatalogPart.toEntity(objectId: String) = RemoteFileEntity(
    objectId, index, chatId, messageId, remoteFileId, uniqueId, fileName, ciphertextSize, ciphertextSha256,
    PartState.CONFIRMED, 0,
)
