package app.ptgallery.crypto

import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.common.io.Hashing
import app.ptgallery.common.io.hexToBytes
import app.ptgallery.common.io.toHex
import app.ptgallery.common.model.MediaKind
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Everything sensitive about a media item. Only ever stored or sent encrypted. */
@Serializable
data class MediaMetadata(
    val displayName: String,
    val mimeType: String,
    val relativePath: String = "",
    val albumName: String = "",
    val dateTakenMs: Long = 0,
    val dateModifiedMs: Long = 0,
    val width: Int = 0,
    val height: Int = 0,
    val durationMs: Long = 0,
    val favorite: Boolean = false,
    /** True when the platform withheld location EXIF because the permission was not granted. */
    val locationMayBeRedacted: Boolean = false,
    /** Stable backup album id (see [CatalogAlbum]); empty in backups made before albums had ids. */
    val albumId: String = "",
)

@Serializable
data class CatalogPart(
    val index: Int,
    val chatId: Long,
    val messageId: Long,
    val remoteFileId: String,
    val uniqueId: String,
    val fileName: String,
    val ciphertextSize: Long,
    /** Empty only for entries rebuilt by the recovery scan; GCM still authenticates the content. */
    val ciphertextSha256: String,
)

/** One version of one media object. Also stored (without parts) in every part's metadata. */
@Serializable
data class CatalogObject(
    val objectId: String,
    val version: Int,
    val previousObjectId: String? = null,
    val kind: MediaKind,
    val plaintextSize: Long,
    val plaintextSha256: String,
    val chunkSize: Int,
    val partPlaintextSize: Long,
    val partCount: Int,
    val metadata: MediaMetadata,
    val createdAtMs: Long,
    val parts: List<CatalogPart> = emptyList(),
    /**
     * Only in the encrypted header of the first part, never in a catalog: a small thumbnail, so
     * that a preview needs only the first bytes of that part.
     */
    val preview: EmbeddedPreview? = null,
) {
    /** Stored in each part header so objects can be rebuilt without a catalog. */
    fun encodeForPart(): ByteArray = CatalogCodec.json.encodeToString(serializer(), copy(parts = emptyList()))
        .toByteArray(Charsets.UTF_8)

    fun isStructurallyValid(): Boolean = OBJECT_ID.matches(objectId) &&
        version >= 1 && plaintextSize >= 0 && partCount >= 1 && SHA256.matches(plaintextSha256)

    val hasAllParts: Boolean get() = parts.size == partCount && parts.map { it.index }.sorted() == (0 until partCount).toList()

    companion object {
        private val OBJECT_ID = Regex("[0-9a-f]{32}")
        private val SHA256 = Regex("[0-9a-f]{64}")

        fun decodeFromPart(bytes: ByteArray): CatalogObject =
            CatalogCodec.parse { CatalogCodec.json.decodeFromString(serializer(), bytes.toString(Charsets.UTF_8)) }
    }
}

/**
 * A JPEG thumbnail padded to a fixed length, so its size says nothing about the picture. It is
 * kept small enough for a part header to stay within the first 64 KiB, which older versions
 * read in their recovery scan.
 */
@Serializable
data class EmbeddedPreview(val jpeg: String, val width: Int, val height: Int, val padding: String = "") {
    /** The thumbnail bytes, or null if they are not a plausible JPEG. */
    fun decode(): ByteArray? {
        val bytes = runCatching { Base64.getDecoder().decode(jpeg) }.getOrNull() ?: return null
        return bytes.takeIf { it.size in 4..MAX_JPEG_BYTES && isJpeg(it) }
    }

    companion object {
        const val MAX_JPEG_BYTES = 30 * 1024

        /**
         * Base64 length of [MAX_JPEG_BYTES] plus room for the written dimensions: the picture, its
         * padding and both numbers always add up to exactly this.
         */
        private const val PADDED_LENGTH = (MAX_JPEG_BYTES + 2) / 3 * 4 + 12
        private const val MAX_DIMENSION = 999_999

        fun isJpeg(bytes: ByteArray): Boolean =
            bytes.size >= 4 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()

        fun of(jpegBytes: ByteArray, width: Int, height: Int): EmbeddedPreview {
            require(isJpeg(jpegBytes) && jpegBytes.size <= MAX_JPEG_BYTES) { "Not a small JPEG" }
            require(width in 0..MAX_DIMENSION && height in 0..MAX_DIMENSION) { "Implausible thumbnail size" }
            val encoded = Base64.getEncoder().encodeToString(jpegBytes)
            val padding = PADDED_LENGTH - encoded.length - width.toString().length - height.toString().length
            return EmbeddedPreview(encoded, width, height, "0".repeat(padding))
        }
    }
}

/** One backed-up album. Its id is stable and independent of any device's folder ids. */
@Serializable
data class CatalogAlbum(
    val id: String,
    val name: String,
    val relativePath: String = "",
    val createdAtMs: Long = 0,
    val updatedAtMs: Long = 0,
    val objectIds: List<String> = emptyList(),
) {
    companion object {
        private val ID = Regex("[0-9a-f]{32}")

        fun isValidId(id: String): Boolean = ID.matches(id)

        /**
         * The id for an album known only by name and folder (backups made before ids existed).
         * It's derived from them, so importing the same backup twice yields the same album.
         */
        fun legacyId(relativePath: String, name: String): String =
            Hashing.sha256Hex("ptg-legacy-album\n$relativePath\n$name".toByteArray(Charsets.UTF_8)).take(32)
    }
}

@Serializable
data class CatalogPerson(val name: String, val objectIds: List<String>)

@Serializable
data class Tombstone(val objectId: String, val deletedAtMs: Long)

@Serializable
data class Catalog(
    val schema: Int = SCHEMA,
    val vaultId: String,
    /** Strictly increasing per vault. */
    val sequence: Long,
    val createdAtMs: Long,
    /** SHA-256 of the previous catalog container, forming a verifiable chain. */
    val previousSha256: String? = null,
    val objects: List<CatalogObject>,
    val tombstones: List<Tombstone> = emptyList(),
    val people: List<CatalogPerson> = emptyList(),
    /** Redundant count checked after decoding to catch a truncated or edited manifest. */
    val objectCount: Int = objects.size,
    /**
     * Albums and their members. Added without a schema change so that older versions can still
     * read newer catalogs; a catalog without it has its albums derived from object metadata.
     */
    val albums: List<CatalogAlbum> = emptyList(),
) {
    companion object {
        const val SCHEMA = 1
    }
}

class OpenedCatalog(val catalog: Catalog, val header: ContainerHeader)

object CatalogCodec {
    private const val MAX_DECOMPRESSED_BYTES = 256 * 1024 * 1024

    internal val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    internal inline fun <T> parse(block: () -> T): T = try {
        block()
    } catch (e: SerializationException) {
        throw AppException(AppError.CatalogCorrupted, e)
    } catch (e: IllegalArgumentException) {
        throw AppException(AppError.CatalogCorrupted, e)
    }

    /** Writes one self-contained encrypted catalog container. */
    fun seal(
        catalog: Catalog,
        vault: VaultKey,
        keySlots: List<KeySlot>,
        sink: OutputStream,
        writer: ContainerWriter = ContainerWriter(),
        random: RandomSource = SecureRandomSource,
    ): WrittenPart {
        require(catalog.vaultId == vault.id.toHex())
        require(catalog.objectCount == catalog.objects.size)
        val compressed = ByteArrayOutputStream()
        GZIPOutputStream(compressed).use {
            it.write(json.encodeToString(Catalog.serializer(), catalog).toByteArray(Charsets.UTF_8))
        }
        val bytes = compressed.toByteArray()
        val chunk = PtgFormat.DEFAULT_CHUNK_BYTES
        val partSize = (PtgFormat.totalChunks(bytes.size.toLong(), chunk).toLong()) * chunk
        val spec = PartSpec(
            ContainerType.CATALOG, ContainerCategory.CATALOG, random.nextBytes(PtgFormat.ID_BYTES),
            0, bytes.size.toLong(), partSize, chunk,
        )
        val summary = "{\"sequence\":${catalog.sequence}}".toByteArray(Charsets.UTF_8)
        return writer.write(spec, vault, keySlots, summary, ByteArrayInputStream(bytes), sink)
    }

    fun open(file: File, vault: VaultKey): OpenedCatalog {
        val plain = ByteArrayOutputStream()
        val part = try {
            file.inputStream().buffered().use { ContainerReader.decrypt(it, vault, plain) }
        } catch (e: AppException) {
            throw when (e.error) {
                AppError.CorruptedData, AppError.MissingChunk -> AppException(AppError.CatalogCorrupted, e)
                else -> e
            }
        }
        if (part.header.type != ContainerType.CATALOG || part.header.partCount != 1) {
            throw AppException(AppError.CatalogCorrupted)
        }
        val text = parse { gunzipBounded(plain.toByteArray()).toString(Charsets.UTF_8) }
        val catalog = parse { json.decodeFromString(Catalog.serializer(), text) }
        if (catalog.schema > Catalog.SCHEMA) throw AppException(AppError.UnsupportedFormat(catalog.schema))
        validate(catalog, part.header.vaultId)
        return OpenedCatalog(catalog, part.header)
    }

    private fun validate(catalog: Catalog, vaultId: ByteArray) {
        val ids = HashSet<String>()
        val valid = runCatching { catalog.vaultId.hexToBytes().contentEquals(vaultId) }.getOrDefault(false) &&
            catalog.objectCount == catalog.objects.size &&
            catalog.objects.all { it.isStructurallyValid() && it.hasAllParts && ids.add(it.objectId) }
        if (!valid) throw AppException(AppError.CatalogCorrupted)
    }

    private fun gunzipBounded(bytes: ByteArray): ByteArray {
        try {
            GZIPInputStream(ByteArrayInputStream(bytes)).use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) return out.toByteArray()
                    out.write(buffer, 0, count)
                    if (out.size() > MAX_DECOMPRESSED_BYTES) throw AppException(AppError.CatalogCorrupted)
                }
            }
        } catch (e: java.io.IOException) {
            throw AppException(AppError.CatalogCorrupted, e)
        }
    }
}

/** Combines this device's view with the newest remote catalog (for example after a restore). */
object CatalogMerger {
    fun merge(
        local: List<CatalogObject>,
        localTombstones: List<Tombstone>,
        remote: Catalog?,
    ): Pair<List<CatalogObject>, List<Tombstone>> {
        val tombstones = LinkedHashMap<String, Tombstone>()
        (remote?.tombstones.orEmpty() + localTombstones).forEach { tombstones[it.objectId] = it }
        val objects = LinkedHashMap<String, CatalogObject>()
        remote?.objects.orEmpty().forEach { objects[it.objectId] = it }
        // The local copy wins: it has the latest metadata for objects this device knows.
        local.forEach { objects[it.objectId] = it }
        tombstones.keys.forEach(objects::remove)
        return objects.values.toList() to tombstones.values.toList()
    }
}
