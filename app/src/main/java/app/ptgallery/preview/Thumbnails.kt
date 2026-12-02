package app.ptgallery.preview

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.graphics.scale
import androidx.core.net.toUri
import androidx.exifinterface.media.ExifInterface
import app.ptgallery.common.model.MediaKind
import app.ptgallery.crypto.EmbeddedPreview
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

class Thumbnail(val jpeg: ByteArray, val width: Int, val height: Int)

/** Makes small upright JPEGs of photos and videos. Behind an interface so tests can fake it. */
interface ThumbnailMaker {
    /** From a file on the device, or null if it can't be read or decoded. */
    suspend fun fromMedia(uri: String, kind: MediaKind, mimeType: String): Thumbnail?

    /** From a decrypted file in app-private storage. */
    suspend fun fromFile(file: File, kind: MediaKind): Thumbnail?
}

/**
 * Thumbnails of backed-up items, kept only in app-private storage so that backups whose
 * originals are gone show at once. Damaged files are removed, and the store is size-limited.
 *
 * @param movedFrom where they used to be kept; what's there is moved over on first use.
 */
class ThumbnailStore(
    private val directory: File,
    private val maxBytes: Long = MAX_BYTES,
    private val movedFrom: File? = null,
) {
    /** The size of everything stored, or -1 until it has been counted. */
    private var total = -1L

    private val moved by lazy {
        val old = movedFrom?.takeIf { it.isDirectory } ?: return@lazy
        directory.mkdirs()
        old.listFiles().orEmpty().filter { it.extension == "jpg" }.forEach { it.renameTo(File(directory, it.name)) }
        old.deleteRecursively()
    }

    fun get(objectId: String): File? {
        moved
        val file = file(objectId) ?: return null
        if (!file.isFile) return null
        if (!isCompleteJpeg(file)) {
            file.delete()
            return null
        }
        return file
    }

    /** @return the cached file, or null if [jpeg] isn't a usable JPEG or can't be written. */
    @Synchronized
    fun put(objectId: String, jpeg: ByteArray): File? {
        moved
        val target = file(objectId) ?: return null
        if (!EmbeddedPreview.isJpeg(jpeg) || jpeg.size > MAX_FILE_BYTES) return null
        val temporary = File(directory, "$objectId.tmp")
        return try {
            directory.mkdirs()
            temporary.writeBytes(jpeg)
            val replaced = if (target.isFile) target.length() else 0
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            // Counted once, then kept up to date: listing thousands of files after every write is slow.
            total = if (total < 0) stored().sumOf { it.length() } else total + jpeg.size - replaced
            if (total > maxBytes) prune()
            target
        } catch (_: IOException) {
            temporary.delete()
            null
        }
    }

    /**
     * The cached files by object id, from one directory listing. They are checked when shown:
     * one that doesn't decode is discarded and fetched again.
     */
    fun present(): Map<String, File> {
        moved
        return stored().associateBy { it.nameWithoutExtension }
    }

    @Synchronized
    fun delete(objectId: String) {
        moved
        file(objectId)?.delete()
        total = -1
    }

    @Synchronized
    fun clear() {
        moved
        directory.deleteRecursively()
        total = -1
    }

    /** Removes thumbnails of backups that no longer exist, and unfinished writes. */
    @Synchronized
    fun retainOnly(objectIds: Set<String>) {
        moved
        directory.listFiles().orEmpty()
            .filter { it.extension != "jpg" || it.nameWithoutExtension !in objectIds }
            .forEach { it.delete() }
        total = -1
    }

    private fun stored(): List<File> = directory.listFiles().orEmpty().filter { it.extension == "jpg" }

    /** Drops the oldest until there's room to spare. */
    private fun prune() {
        val files = stored()
        var size = files.sumOf { it.length() }
        for (file in files.sortedBy { it.lastModified() }) {
            if (size <= maxBytes * 4 / 5) break
            size -= file.length()
            file.delete()
        }
        total = size
    }

    /** Object ids are 32 hex characters, which also rules out any path in a file name. */
    private fun file(objectId: String): File? =
        if (OBJECT_ID.matches(objectId)) File(directory, "$objectId.jpg") else null

    private fun isCompleteJpeg(file: File): Boolean = try {
        RandomAccessFile(file, "r").use { access ->
            if (access.length() < 4) return false
            val head = ByteArray(3).also(access::readFully)
            access.seek(access.length() - 2)
            val tail = ByteArray(2).also(access::readFully)
            EmbeddedPreview.isJpeg(head + 0.toByte()) && tail[0] == 0xFF.toByte() && tail[1] == 0xD9.toByte()
        }
    } catch (_: IOException) {
        false
    }

    private companion object {
        const val MAX_BYTES = 500L * 1024 * 1024
        const val MAX_FILE_BYTES = 256 * 1024
        val OBJECT_ID = Regex("[0-9a-f]{32}")
    }
}

class AndroidThumbnailMaker(private val context: Context, private val io: CoroutineDispatcher) : ThumbnailMaker {
    override suspend fun fromMedia(uri: String, kind: MediaKind, mimeType: String): Thumbnail? = withContext(io) {
        val parsed = uri.toUri()
        guarded {
            when {
                kind == MediaKind.VIDEO -> videoFrame { it.setDataSource(context, parsed) }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ->
                    decode(ImageDecoder.createSource(context.contentResolver, parsed))

                else -> decodeLegacy { context.contentResolver.openInputStream(parsed) }
            }
        }
    }

    override suspend fun fromFile(file: File, kind: MediaKind): Thumbnail? = withContext(io) {
        guarded {
            when {
                kind == MediaKind.VIDEO -> videoFrame { it.setDataSource(file.absolutePath) }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> decode(ImageDecoder.createSource(file))
                else -> decodeLegacy { file.inputStream() }
            }
        }
    }

    private inline fun guarded(load: () -> Bitmap?): Thumbnail? = try {
        load()?.let(::encode)
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    } catch (_: RuntimeException) {
        // Decoders report damaged or unsupported input with assorted runtime exceptions.
        null
    }

    /** ImageDecoder applies EXIF orientation itself. */
    @RequiresApi(Build.VERSION_CODES.P)
    private fun decode(source: ImageDecoder.Source): Bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val longest = maxOf(info.size.width, info.size.height)
        if (longest > MAX_SIDE) {
            decoder.setTargetSize(
                (info.size.width * MAX_SIDE / longest).coerceAtLeast(1),
                (info.size.height * MAX_SIDE / longest).coerceAtLeast(1),
            )
        }
    }

    private fun decodeLegacy(open: () -> InputStream?): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open()?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_SIDE) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = open()?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null
        val degrees = open()?.use { ExifInterface(it).rotationDegrees } ?: 0
        if (degrees == 0) return bitmap
        val rotation = Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, rotation, true)
    }

    private fun videoFrame(setSource: (MediaMetadataRetriever) -> Unit): Bitmap? {
        val retriever = MediaMetadataRetriever()
        try {
            setSource(retriever)
            return retriever.getFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.frameAtTime
        } finally {
            retriever.release()
        }
    }

    /** Scales to at most [MAX_SIDE] and lowers quality, then size, until it fits in a part header. */
    private fun encode(bitmap: Bitmap): Thumbnail? {
        val longest = maxOf(bitmap.width, bitmap.height)
        var current = if (longest <= MAX_SIDE) {
            bitmap
        } else {
            bitmap.scale((bitmap.width * MAX_SIDE / longest).coerceAtLeast(1), (bitmap.height * MAX_SIDE / longest).coerceAtLeast(1))
        }
        repeat(ATTEMPTS) {
            for (quality in QUALITIES) {
                val out = ByteArrayOutputStream()
                current.compress(Bitmap.CompressFormat.JPEG, quality, out)
                if (out.size() <= EmbeddedPreview.MAX_JPEG_BYTES) {
                    return Thumbnail(out.toByteArray(), current.width, current.height)
                }
            }
            current = current.scale((current.width * 3 / 4).coerceAtLeast(1), (current.height * 3 / 4).coerceAtLeast(1))
        }
        return null
    }

    private companion object {
        const val MAX_SIDE = 320
        const val ATTEMPTS = 4
        val QUALITIES = intArrayOf(80, 65, 50)
    }
}
