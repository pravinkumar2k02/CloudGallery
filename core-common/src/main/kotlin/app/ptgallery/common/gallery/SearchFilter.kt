package app.ptgallery.common.gallery

import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.model.MediaKind
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

enum class BackupFilter { ANY, BACKED_UP, NOT_BACKED_UP, PENDING, FAILED }

data class SearchableMedia(
    val key: String,
    val displayName: String,
    val kind: MediaKind,
    val takenAtMs: Long,
    val albumId: String,
    val albumName: String,
    val folder: String,
    val favorite: Boolean,
    val status: BackupStatus,
    val durationMs: Long,
    val personNames: List<String>,
)

data class SearchCriteria(
    /** Case-insensitive match on file name, album, folder or person name. */
    val text: String = "",
    val person: String? = null,
    val albumId: String? = null,
    val folder: String? = null,
    val kind: MediaKind? = null,
    val from: LocalDate? = null,
    val to: LocalDate? = null,
    val favoritesOnly: Boolean = false,
    val backup: BackupFilter = BackupFilter.ANY,
    val minDurationMs: Long? = null,
    val maxDurationMs: Long? = null,
) {
    val isEmpty: Boolean get() = this == SearchCriteria()
}

/** Plain metadata search. There is deliberately no object, place, OCR or semantic search. */
object SearchEngine {
    fun matches(media: SearchableMedia, c: SearchCriteria, zone: ZoneId): Boolean {
        val text = c.text.trim()
        if (text.isNotEmpty()) {
            val hit = media.displayName.contains(text, ignoreCase = true) ||
                media.albumName.contains(text, ignoreCase = true) ||
                media.folder.contains(text, ignoreCase = true) ||
                media.personNames.any { it.contains(text, ignoreCase = true) }
            if (!hit) return false
        }
        if (c.person != null && media.personNames.none { it.equals(c.person, ignoreCase = true) }) return false
        if (c.albumId != null && media.albumId != c.albumId) return false
        if (c.folder != null && !media.folder.contains(c.folder, ignoreCase = true)) return false
        if (c.kind != null && media.kind != c.kind) return false
        if (c.favoritesOnly && !media.favorite) return false
        if (c.from != null || c.to != null) {
            val date = Instant.ofEpochMilli(media.takenAtMs).atZone(zone).toLocalDate()
            if (c.from != null && date.isBefore(c.from)) return false
            if (c.to != null && date.isAfter(c.to)) return false
        }
        if (c.minDurationMs != null || c.maxDurationMs != null) {
            if (media.kind != MediaKind.VIDEO) return false
            if (c.minDurationMs != null && media.durationMs < c.minDurationMs) return false
            if (c.maxDurationMs != null && media.durationMs > c.maxDurationMs) return false
        }
        return when (c.backup) {
            BackupFilter.ANY -> true
            BackupFilter.BACKED_UP -> media.status.hasRemoteCopy
            BackupFilter.NOT_BACKED_UP -> !media.status.hasRemoteCopy
            BackupFilter.PENDING -> media.status.isPending || media.status == BackupStatus.PAUSED
            BackupFilter.FAILED -> media.status.isFailed
        }
    }
}
