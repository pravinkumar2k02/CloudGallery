package app.ptgallery.common.telegram

/**
 * Everything Telegram can read about an upload. Names contain only random identifiers and
 * counters, and captions are constants: no file names, dates, places, albums or people.
 */
object RemoteNaming {
    const val MEDIA_CAPTION = "PTG1 M"
    const val CATALOG_CAPTION = "PTG1 C"

    sealed interface Parsed {
        data class MediaPart(val objectId: String, val partIndex: Int) : Parsed
        data class Catalog(val vaultId: String, val sequence: Long) : Parsed
    }

    private val mediaName = Regex("ptg_([0-9a-f]{32})_(\\d{1,6})_([0-9a-f]{16})\\.ptg")
    private val catalogName = Regex("ptgc_([0-9a-f]{32})_(\\d{1,18})_([0-9a-f]{16})\\.ptg")

    /** [attempt] is random per encryption, so a name identifies one exact ciphertext. */
    fun mediaFileName(objectId: String, partIndex: Int, attempt: String): String =
        "ptg_${objectId}_${partIndex}_$attempt.ptg".also { require(mediaName.matches(it)) }

    fun catalogFileName(vaultId: String, sequence: Long, attempt: String): String =
        "ptgc_${vaultId}_${sequence}_$attempt.ptg".also { require(catalogName.matches(it)) }

    fun parse(fileName: String): Parsed? {
        mediaName.matchEntire(fileName)?.let {
            return Parsed.MediaPart(it.groupValues[1], it.groupValues[2].toInt())
        }
        catalogName.matchEntire(fileName)?.let {
            return Parsed.Catalog(it.groupValues[1], it.groupValues[2].toLong())
        }
        return null
    }
}
