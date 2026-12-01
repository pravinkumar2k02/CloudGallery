package app.ptgallery.data.media

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import app.ptgallery.common.backup.BackupSizeLimit
import app.ptgallery.common.backup.ChangeStamp
import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.common.io.Hashing
import app.ptgallery.common.model.MediaKind
import app.ptgallery.data.db.MediaOrigin
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** The permissions to request on this Android version, and what the grant state means. */
object MediaPermissions {
    fun required(): Array<String> = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
        )

        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
        )

        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    /** Optional: without it, backups of photos taken with location lose their GPS tags. */
    fun locationMetadata(): String? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Manifest.permission.ACCESS_MEDIA_LOCATION else null

    @SuppressLint("InlinedApi") // Newer permission names are only evaluated when [sdk] has them.
    fun evaluate(sdk: Int, isGranted: (String) -> Boolean): MediaAccess {
        if (sdk < Build.VERSION_CODES.TIRAMISU) {
            return if (isGranted(Manifest.permission.READ_EXTERNAL_STORAGE)) MediaAccess.FULL else MediaAccess.NONE
        }
        val images = isGranted(Manifest.permission.READ_MEDIA_IMAGES)
        val videos = isGranted(Manifest.permission.READ_MEDIA_VIDEO)
        return when {
            images && videos -> MediaAccess.FULL
            images || videos -> MediaAccess.PARTIAL
            sdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                isGranted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) -> MediaAccess.PARTIAL

            else -> MediaAccess.NONE
        }
    }
}

class MediaStoreSource(private val context: Context, private val io: CoroutineDispatcher) : MediaSource {
    private val resolver get() = context.contentResolver

    private fun granted(permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    override fun access(): MediaAccess = MediaPermissions.evaluate(Build.VERSION.SDK_INT, ::granted)

    override fun mountedVolumes(): Set<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) MediaStore.getExternalVolumeNames(context) else setOf(LEGACY_VOLUME)

    override suspend fun scan(): List<ScannedMedia> = withContext(io) {
        if (access() == MediaAccess.NONE) throw AppException(AppError.MediaPermissionRevoked)
        try {
            query(MediaKind.PHOTO) + query(MediaKind.VIDEO)
        } catch (e: SecurityException) {
            throw AppException(AppError.MediaPermissionRevoked, e)
        }
    }

    private suspend fun query(kind: MediaKind): List<ScannedMedia> {
        val collection = collection(kind, null)
        val results = ArrayList<ScannedMedia>()
        val cursor = resolver.query(collection, projection(kind), null, null, "${MediaStore.MediaColumns.DATE_ADDED} DESC")
            ?: throw AppException(AppError.MediaUnreadable)
        cursor.use {
            while (it.moveToNext()) {
                coroutineContext.ensureActive()
                toScanned(it, kind)?.let(results::add)
            }
        }
        return results
    }

    private fun collection(kind: MediaKind, volume: String?): Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val name = volume ?: MediaStore.VOLUME_EXTERNAL
        if (kind == MediaKind.PHOTO) MediaStore.Images.Media.getContentUri(name) else MediaStore.Video.Media.getContentUri(name)
    } else {
        if (kind == MediaKind.PHOTO) MediaStore.Images.Media.EXTERNAL_CONTENT_URI else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
    }

    private fun projection(kind: MediaKind): Array<String> = buildList {
        add(MediaStore.MediaColumns._ID)
        add(MediaStore.MediaColumns.DISPLAY_NAME)
        add(MediaStore.MediaColumns.MIME_TYPE)
        add(MediaStore.MediaColumns.SIZE)
        add(DATE_TAKEN)
        add(MediaStore.MediaColumns.DATE_ADDED)
        add(MediaStore.MediaColumns.DATE_MODIFIED)
        add(MediaStore.MediaColumns.WIDTH)
        add(MediaStore.MediaColumns.HEIGHT)
        add(BUCKET_ID)
        add(BUCKET_NAME)
        if (kind == MediaKind.VIDEO) add(DURATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            add(MediaStore.MediaColumns.RELATIVE_PATH)
            add(MediaStore.MediaColumns.VOLUME_NAME)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            add(MediaStore.MediaColumns.IS_FAVORITE)
            add(MediaStore.MediaColumns.GENERATION_MODIFIED)
        }
    }.toTypedArray()

    private fun toScanned(cursor: Cursor, kind: MediaKind): ScannedMedia? {
        fun index(column: String) = cursor.getColumnIndex(column)
        fun text(column: String) = index(column).let { if (it < 0) "" else cursor.getString(it).orEmpty() }
        fun number(column: String) = index(column).let { if (it < 0) 0L else cursor.getLong(it) }

        val id = number(MediaStore.MediaColumns._ID)
        val volume = text(VOLUME_NAME).ifEmpty { LEGACY_VOLUME }
        val itemUri = ContentUris.withAppendedId(
            collection(kind, volume.takeIf { Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q }), id,
        )
        // Zero-length files are still being written or broken; they're skipped.
        val size = resolveSize(number(MediaStore.MediaColumns.SIZE), itemUri) ?: return null
        val added = number(MediaStore.MediaColumns.DATE_ADDED)
        val modified = number(MediaStore.MediaColumns.DATE_MODIFIED)
        val taken = number(DATE_TAKEN).takeIf { it > 0 } ?: ((added.takeIf { it > 0 } ?: modified) * 1000)
        val bucket = text(BUCKET_NAME)
        val relative = text(RELATIVE_PATH)
        return ScannedMedia(
            mediaKey = "ms:$volume:$id",
            uri = itemUri.toString(),
            mediaStoreId = id,
            volumeName = volume,
            origin = MediaOrigin.MEDIA_STORE,
            kind = kind,
            displayName = text(MediaStore.MediaColumns.DISPLAY_NAME).ifEmpty { "media-$id" },
            mimeType = text(MediaStore.MediaColumns.MIME_TYPE).ifEmpty { fallbackMime(kind) },
            sizeBytes = size,
            takenAtMs = taken,
            dateAddedSec = added,
            dateModifiedSec = modified,
            generation = number(GENERATION_MODIFIED),
            width = number(MediaStore.MediaColumns.WIDTH).toInt(),
            height = number(MediaStore.MediaColumns.HEIGHT).toInt(),
            durationMs = if (kind == MediaKind.VIDEO) number(DURATION) else 0,
            bucketId = "$volume:${text(BUCKET_ID)}",
            bucketName = bucket.ifEmpty { "Other" },
            relativePath = relative.ifEmpty { bucket },
            favorite = number(IS_FAVORITE) == 1L,
        )
    }

    /**
     * MediaStore can report no size, or a stale zero. The file itself is then asked.
     *
     * @return null for an empty file, or [BackupSizeLimit.UNKNOWN_SIZE] if no size can be found.
     */
    private fun resolveSize(reported: Long, uri: Uri): Long? {
        if (reported > 0) return reported
        val measured = fileSize(uri)
        return when {
            measured > 0 -> measured
            measured == 0L -> null
            else -> BackupSizeLimit.UNKNOWN_SIZE
        }
    }

    /** The length reported by the open file, or -1 if it can't be determined. */
    private fun fileSize(uri: Uri): Long {
        try {
            resolver.openAssetFileDescriptor(uri, "r")?.use { descriptor ->
                if (descriptor.length >= 0) return descriptor.length
                val stat = descriptor.parcelFileDescriptor.statSize
                if (stat >= 0) return stat
            }
        } catch (_: IOException) {
            return BackupSizeLimit.UNKNOWN_SIZE
        } catch (_: SecurityException) {
            return BackupSizeLimit.UNKNOWN_SIZE
        } catch (_: IllegalArgumentException) {
            return BackupSizeLimit.UNKNOWN_SIZE
        } catch (_: UnsupportedOperationException) {
            return BackupSizeLimit.UNKNOWN_SIZE
        }
        return BackupSizeLimit.UNKNOWN_SIZE
    }

    override suspend fun stamp(uri: String, origin: MediaOrigin): ChangeStamp? = withContext(io) {
        try {
            if (origin == MediaOrigin.PHOTO_PICKER) {
                val picked = describePickedBlocking(uri.toUri()) ?: return@withContext null
                return@withContext picked.stamp
            }
            val columns = buildList {
                add(MediaStore.MediaColumns.SIZE)
                add(MediaStore.MediaColumns.DATE_MODIFIED)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) add(MediaStore.MediaColumns.GENERATION_MODIFIED)
            }.toTypedArray()
            resolver.query(uri.toUri(), columns, null, null, null)?.use {
                if (!it.moveToFirst()) return@use null
                ChangeStamp(it.getLong(0), it.getLong(1), if (it.columnCount > 2) it.getLong(2) else 0)
            }
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    override suspend fun describePicked(uri: String): ScannedMedia? = withContext(io) {
        try {
            describePickedBlocking(uri.toUri())
        } catch (_: SecurityException) {
            null
        }
    }

    private fun describePickedBlocking(uri: Uri): ScannedMedia? {
        val mime = resolver.getType(uri) ?: return null
        val kind = when {
            mime.startsWith("image/") -> MediaKind.PHOTO
            mime.startsWith("video/") -> MediaKind.VIDEO
            else -> return null
        }
        var name = ""
        var size = 0L
        var modified = 0L
        var duration = 0L
        resolver.query(uri, null, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return null
            fun long(column: String) = cursor.getColumnIndex(column).let { if (it < 0) 0L else cursor.getLong(it) }
            cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = cursor.getString(it).orEmpty() }
            size = long(OpenableColumns.SIZE)
            // The picker reports the capture time in milliseconds.
            modified = long("datetaken").takeIf { it > 0 } ?: (long(MediaStore.MediaColumns.DATE_MODIFIED) * 1000)
            duration = long("duration")
        } ?: return null
        size = resolveSize(size, uri) ?: return null
        val key = "pick:" + Hashing.sha256Hex(uri.toString().toByteArray()).take(32)
        val seconds = modified / 1000
        return ScannedMedia(
            key, uri.toString(), 0, "", MediaOrigin.PHOTO_PICKER, kind, name.ifEmpty { "selected-item" }, mime, size,
            modified, seconds, seconds, 0, 0, 0, duration, "picker", "Selected items", "Selected items", false,
        )
    }

    override fun open(uri: String, origin: MediaOrigin, offset: Long): OpenedMedia {
        val parsed = uri.toUri()
        var redacted = false
        var target = parsed
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (origin == MediaOrigin.MEDIA_STORE && granted(Manifest.permission.ACCESS_MEDIA_LOCATION)) {
                target = requireOriginal(parsed)
            } else {
                // Picker items and ungranted access return location-redacted bytes.
                redacted = true
            }
        }
        try {
            val stream = resolver.openInputStream(target) ?: throw AppException(AppError.MediaUnreadable)
            try {
                skipFully(stream, offset)
            } catch (e: Throwable) {
                stream.close()
                throw e
            }
            return OpenedMedia(stream, redacted)
        } catch (e: FileNotFoundException) {
            throw AppException(AppError.MediaRemoved, e)
        } catch (e: SecurityException) {
            throw AppException(AppError.MediaPermissionRevoked, e)
        } catch (e: IOException) {
            throw AppException(AppError.MediaUnreadable, e)
        } catch (e: UnsupportedOperationException) {
            throw AppException(AppError.MediaUnreadable, e)
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun requireOriginal(uri: Uri): Uri = MediaStore.setRequireOriginal(uri)

    private fun skipFully(stream: InputStream, offset: Long) {
        var remaining = offset
        val scratch = ByteArray(64 * 1024)
        while (remaining > 0) {
            val skipped = stream.skip(remaining)
            if (skipped > 0) {
                remaining -= skipped
            } else {
                val read = stream.read(scratch, 0, minOf(scratch.size.toLong(), remaining).toInt())
                if (read < 0) throw AppException(AppError.MediaModified)
                remaining -= read
            }
        }
    }

    private fun fallbackMime(kind: MediaKind) = if (kind == MediaKind.PHOTO) "image/jpeg" else "video/mp4"

    // Column names are literals because the constants were only made public on newer API levels.
    private companion object {
        const val LEGACY_VOLUME = "external"
        const val DATE_TAKEN = "datetaken"
        const val BUCKET_ID = "bucket_id"
        const val BUCKET_NAME = "bucket_display_name"
        const val DURATION = "duration"
        const val RELATIVE_PATH = "relative_path"
        const val VOLUME_NAME = "volume_name"
        const val IS_FAVORITE = "is_favorite"
        const val GENERATION_MODIFIED = "generation_modified"
    }
}
