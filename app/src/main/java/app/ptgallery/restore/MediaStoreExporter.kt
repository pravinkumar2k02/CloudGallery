package app.ptgallery.restore

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.net.toUri
import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.common.model.MediaKind
import app.ptgallery.crypto.MediaMetadata
import java.io.File
import java.io.IOException

/** Exports through MediaStore. The system decides what of the original metadata it keeps. */
class MediaStoreExporter(private val context: Context) : MediaExporter {
    private val resolver get() = context.contentResolver

    override fun targetFolder(kind: MediaKind, originalRelativePath: String): String =
        allowedFolder(kind, originalRelativePath)

    private fun collection(kind: MediaKind): Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        if (kind == MediaKind.PHOTO) {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
    } else {
        if (kind == MediaKind.PHOTO) MediaStore.Images.Media.EXTERNAL_CONTENT_URI else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
    }

    override suspend fun findByName(kind: MediaKind, folder: String, displayName: String): List<ExistingMedia> {
        val base = collection(kind)
        val ownershipKnown = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        val columns = buildList {
            add(MediaStore.MediaColumns._ID)
            if (ownershipKnown) add(MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
        }.toTypedArray()
        var selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ?"
        val arguments = mutableListOf(displayName)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            selection += " AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?"
            arguments += folder
        }
        val found = ArrayList<ExistingMedia>()
        resolver.query(base, columns, selection, arguments.toTypedArray(), null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val uri = Uri.withAppendedPath(base, cursor.getLong(0).toString()).toString()
                // Before Android 10 ownership cannot be established, so nothing is replaceable.
                val mine = ownershipKnown && cursor.getString(1) == context.packageName
                found += ExistingMedia(uri, mine)
            }
        }
        return found
    }

    override suspend fun export(source: File, kind: MediaKind, metadata: MediaMetadata, folder: String): String {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, safeName(metadata.displayName))
            put(MediaStore.MediaColumns.MIME_TYPE, metadata.mimeType)
            if (metadata.dateTakenMs > 0) put("datetaken", metadata.dateTakenMs)
            if (metadata.dateModifiedMs > 0) put(MediaStore.MediaColumns.DATE_MODIFIED, metadata.dateModifiedMs / 1000)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }
        val uri = try {
            resolver.insert(collection(kind), values)
        } catch (e: IllegalArgumentException) {
            throw AppException(AppError.ExportFailed, e)
        } ?: throw AppException(AppError.ExportFailed)
        var complete = false
        try {
            resolver.openOutputStream(uri, "w")?.use { output -> source.inputStream().use { it.copyTo(output) } }
                ?: throw AppException(AppError.ExportFailed)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            }
            complete = true
            return uri.toString()
        } catch (e: IOException) {
            throw AppException(AppError.InsufficientStorage(source.length()), e)
        } finally {
            if (!complete) resolver.delete(uri, null, null)
        }
    }

    override suspend fun delete(uri: String): Boolean = try {
        resolver.delete(uri.toUri(), null, null) > 0
    } catch (_: SecurityException) {
        false
    }

    companion object {
        const val APP_FOLDER = "PrivateTelegramGallery"

        private fun safeName(name: String): String =
            name.replace(Regex("[\\\\/\\u0000-\\u001f]"), "_").trim('.', ' ').take(180).ifEmpty { "restored" }

        /** Android only accepts certain top-level folders per media type. */
        fun allowedFolder(kind: MediaKind, original: String): String {
            val roots = if (kind == MediaKind.PHOTO) listOf("DCIM", "Pictures") else listOf("DCIM", "Movies", "Pictures")
            val segments = original.split('/').filter { it.isNotBlank() }
            val safe = segments.isNotEmpty() && segments.first() in roots && segments.none { it == ".." || it == "." }
            return if (safe) {
                segments.joinToString("/", postfix = "/")
            } else {
                "${if (kind == MediaKind.PHOTO) "Pictures" else "Movies"}/$APP_FOLDER/"
            }
        }
    }
}
