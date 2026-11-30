package app.ptgallery.restore

import app.ptgallery.common.model.MediaKind
import app.ptgallery.crypto.MediaMetadata
import java.io.File

data class ExistingMedia(val uri: String, val createdByThisApp: Boolean)

/** Writing to the public media collection happens only through this, and only on request. */
interface MediaExporter {
    /** The original folder where Android allows writing it, otherwise an app folder. */
    fun targetFolder(kind: MediaKind, originalRelativePath: String): String

    suspend fun findByName(kind: MediaKind, folder: String, displayName: String): List<ExistingMedia>

    /** @return the new content URI. */
    suspend fun export(source: File, kind: MediaKind, metadata: MediaMetadata, folder: String): String

    /** Only ever called for items this app created. */
    suspend fun delete(uri: String): Boolean
}

fun interface LocationStripper {
    /**
     * Returns a copy of [source] without location metadata, created in [workDirectory].
     *
     * @throws app.ptgallery.common.error.AppException LocationRemovalUnsupported if removal
     *   cannot be guaranteed. The caller must not fall back to exporting with location.
     */
    fun strip(source: File, mimeType: String, workDirectory: File): File
}
