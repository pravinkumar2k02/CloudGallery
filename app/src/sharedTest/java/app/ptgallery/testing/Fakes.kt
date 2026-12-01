package app.ptgallery.testing

import app.ptgallery.common.backup.ChangeStamp
import app.ptgallery.common.backup.DeviceConditions
import app.ptgallery.common.backup.NetworkSnapshot
import app.ptgallery.common.backup.Transport
import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.common.model.MediaKind
import app.ptgallery.crypto.MediaMetadata
import app.ptgallery.crypto.PasswordKdf
import app.ptgallery.data.db.MediaOrigin
import app.ptgallery.data.media.MediaAccess
import app.ptgallery.data.media.MediaSource
import app.ptgallery.data.media.OpenedMedia
import app.ptgallery.data.media.ScannedMedia
import app.ptgallery.data.network.DeviceConditionsProvider
import app.ptgallery.data.network.NetworkStatusProvider
import app.ptgallery.data.security.DeviceCipher
import app.ptgallery.data.settings.AppSettings
import app.ptgallery.data.settings.SettingsStore
import app.ptgallery.preview.Thumbnail
import app.ptgallery.preview.ThumbnailMaker
import app.ptgallery.restore.ExistingMedia
import app.ptgallery.restore.LocationStripper
import app.ptgallery.restore.MediaExporter
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

val WIFI = NetworkSnapshot(Transport.WIFI, validated = true, metered = false, roaming = false, dataSaverRestricted = false)
val MOBILE = NetworkSnapshot(Transport.CELLULAR, validated = true, metered = true, roaming = false, dataSaverRestricted = false)

class FakeNetwork(initial: NetworkSnapshot = WIFI) : NetworkStatusProvider {
    val state = MutableStateFlow(initial)
    override fun current() = state.value
    override val changes: Flow<NetworkSnapshot> = state
}

class FakeConditions : DeviceConditionsProvider {
    @Volatile var value = DeviceConditions(charging = true, batteryPercent = 90, powerSaveMode = false, thermallyThrottled = false)
    override fun current() = value
}

class InMemorySettings(initial: AppSettings = AppSettings()) : SettingsStore {
    private val state = MutableStateFlow(initial)
    override val settings: Flow<AppSettings> = state
    override suspend fun current() = settings.first()
    override suspend fun update(transform: (AppSettings) -> AppSettings) = state.update(transform)
}

/** Stands in for Android Keystore: a real AES-GCM key held in memory. */
class SoftwareDeviceCipher(private val key: ByteArray = Random.nextBytes(32)) : DeviceCipher {
    override fun seal(plaintext: ByteArray, aad: ByteArray): ByteArray {
        val iv = Random.nextBytes(12)
        return iv + cipher(Cipher.ENCRYPT_MODE, iv, aad).doFinal(plaintext)
    }

    override fun open(sealed: ByteArray, aad: ByteArray): ByteArray = try {
        cipher(Cipher.DECRYPT_MODE, sealed.copyOf(12), aad).doFinal(sealed, 12, sealed.size - 12)
    } catch (e: AEADBadTagException) {
        throw AppException(AppError.KeystoreKeyInvalidated, e)
    }

    private fun cipher(mode: Int, iv: ByteArray, aad: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        updateAAD(aad)
    }
}

/** Fast and deterministic; the real Argon2id is covered by core-crypto tests. */
val FastKdf = PasswordKdf { password, salt, settings ->
    MessageDigest.getInstance("SHA-256").run {
        update(password)
        update(salt)
        update("${settings.memoryKiB}/${settings.iterations}".toByteArray())
        digest()
    }
}

class FakeMediaSource : MediaSource {
    class Entry(var media: ScannedMedia, var bytes: ByteArray)

    val entries = LinkedHashMap<String, Entry>()
    @Volatile var accessLevel = MediaAccess.FULL
    var locationRedacted = false

    private var nextId = 1L

    fun add(
        name: String,
        bytes: ByteArray,
        kind: MediaKind = MediaKind.PHOTO,
        bucket: String = "Camera",
        takenAtMs: Long = 1_700_000_000_000,
        mimeType: String = if (kind == MediaKind.PHOTO) "image/jpeg" else "video/mp4",
        /** What MediaStore reports; -1 when the size can't be determined. */
        reportedSize: Long = bytes.size.toLong(),
    ): String {
        val id = nextId++
        val key = "ms:external:$id"
        val collection = if (kind == MediaKind.PHOTO) "images" else "video"
        val media = ScannedMedia(
            key, "content://media/external/$collection/media/$id", id, "external", MediaOrigin.MEDIA_STORE, kind, name,
            mimeType, reportedSize, takenAtMs, takenAtMs / 1000,
            takenAtMs / 1000, 1, 100, 100, if (kind == MediaKind.VIDEO) 5_000 else 0, "external:$bucket", bucket,
            "DCIM/$bucket/", false,
        )
        entries[key] = Entry(media, bytes)
        return key
    }

    /** The item's folder changes in place, as when a gallery app moves a file. */
    fun move(key: String, bucket: String) {
        val entry = entries.getValue(key)
        entry.media = entry.media.copy(bucketId = "external:$bucket", bucketName = bucket, relativePath = "DCIM/$bucket/")
    }

    fun uri(key: String): String = entries.getValue(key).media.uri

    fun modify(key: String, bytes: ByteArray) {
        val entry = entries.getValue(key)
        entry.bytes = bytes
        entry.media = entry.media.copy(
            sizeBytes = bytes.size.toLong(), dateModifiedSec = entry.media.dateModifiedSec + 60,
            generation = entry.media.generation + 1,
        )
    }

    fun rename(key: String, name: String) {
        val entry = entries.getValue(key)
        entry.media = entry.media.copy(displayName = name)
    }

    fun remove(key: String) {
        entries.remove(key)
    }

    override fun access() = accessLevel
    override fun mountedVolumes() = setOf("external")
    override suspend fun scan() = entries.values.map { it.media }

    private fun byUri(uri: String) = entries.values.firstOrNull { it.media.uri == uri }

    override suspend fun stamp(uri: String, origin: MediaOrigin): ChangeStamp? = byUri(uri)?.media?.stamp
    override suspend fun describePicked(uri: String): ScannedMedia? = null

    override fun open(uri: String, origin: MediaOrigin, offset: Long): OpenedMedia {
        if (accessLevel == MediaAccess.NONE) throw AppException(AppError.MediaPermissionRevoked)
        val entry = byUri(uri) ?: throw AppException(AppError.MediaRemoved)
        val start = offset.toInt()
        return OpenedMedia(entry.bytes.inputStream(start, entry.bytes.size - start), locationRedacted)
    }
}

/** Records exports instead of touching a real media collection. */
class FakeExporter(private val directory: File) : MediaExporter {
    class Item(val uri: String, val folder: String, val name: String, val bytes: ByteArray, val mine: Boolean)

    val items = ArrayList<Item>()
    private var next = 1

    override fun targetFolder(kind: MediaKind, originalRelativePath: String) = originalRelativePath

    override suspend fun findByName(kind: MediaKind, folder: String, displayName: String) =
        items.filter { it.folder == folder && it.name == displayName }.map { ExistingMedia(it.uri, it.mine) }

    override suspend fun export(source: File, kind: MediaKind, metadata: MediaMetadata, folder: String): String {
        val uri = "content://exported/${next++}"
        items += Item(uri, folder, metadata.displayName, source.readBytes(), true)
        return uri
    }

    override suspend fun delete(uri: String) = items.removeAll { it.uri == uri }
}

/** Bytes that pass the JPEG checks: start-of-image marker, a payload, end-of-image marker. */
fun fakeJpeg(payload: String): ByteArray =
    byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) + payload.toByteArray() +
        byteArrayOf(0xFF.toByte(), 0xD9.toByte())

/** Stands in for Android's image and video decoders. */
class FakeThumbnailMaker : ThumbnailMaker {
    @Volatile var supported = true
    val fromMediaCalls = CopyOnWriteArrayList<String>()
    val fromFileCalls = CopyOnWriteArrayList<String>()

    override suspend fun fromMedia(uri: String, kind: MediaKind, mimeType: String): Thumbnail? {
        fromMediaCalls += uri
        return if (supported) Thumbnail(fakeJpeg("thumbnail of $uri"), 32, 24) else null
    }

    override suspend fun fromFile(file: File, kind: MediaKind): Thumbnail? {
        fromFileCalls += file.name
        return if (supported) Thumbnail(fakeJpeg("thumbnail of ${file.name}"), 32, 24) else null
    }
}

class FakeStripper : LocationStripper {
    var supported = true

    override fun strip(source: File, mimeType: String, workDirectory: File): File {
        if (!supported) throw AppException(AppError.LocationRemovalUnsupported)
        workDirectory.mkdirs()
        return File(workDirectory, "clean-${source.name}").apply { writeBytes("stripped:".toByteArray() + source.readBytes()) }
    }
}
