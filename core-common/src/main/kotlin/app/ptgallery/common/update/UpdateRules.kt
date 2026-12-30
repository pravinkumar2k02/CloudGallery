package app.ptgallery.common.update

import java.net.URI

/**
 * A release version such as `1.8.0`, `v1.8.0` or `1.8.0-rc1`. Pre-releases sort before the
 * release they lead up to, so `1.8.0-rc1 < 1.8.0`.
 */
class AppVersion private constructor(val numbers: List<Int>, val suffix: String) : Comparable<AppVersion> {

    override fun compareTo(other: AppVersion): Int {
        for (i in 0 until maxOf(numbers.size, other.numbers.size)) {
            val a = numbers.getOrElse(i) { 0 }
            val b = other.numbers.getOrElse(i) { 0 }
            if (a != b) return a.compareTo(b)
        }
        return when {
            suffix == other.suffix -> 0
            suffix.isEmpty() -> 1
            other.suffix.isEmpty() -> -1
            else -> suffix.compareTo(other.suffix, ignoreCase = true)
        }
    }

    override fun equals(other: Any?): Boolean = other is AppVersion && compareTo(other) == 0

    override fun hashCode(): Int = numbers.dropLastWhile { it == 0 }.hashCode() * 31 + suffix.lowercase().hashCode()

    override fun toString(): String = numbers.joinToString(".") + if (suffix.isEmpty()) "" else "-$suffix"

    companion object {
        private const val MAX_PARTS = 4
        private const val MAX_DIGITS = 9

        /** Null for anything that isn't a plain dotted version, so odd tags are never offered as updates. */
        fun parse(text: String): AppVersion? {
            val trimmed = text.trim().removePrefix("v").removePrefix("V")
            val split = trimmed.indexOfFirst { it == '-' || it == '+' }
            val core = if (split < 0) trimmed else trimmed.substring(0, split)
            val suffix = if (split < 0) "" else trimmed.substring(split + 1)
            val parts = core.split('.')
            if (parts.isEmpty() || parts.size > MAX_PARTS) return null
            val numbers = parts.map { part ->
                if (part.isEmpty() || part.length > MAX_DIGITS || !part.all { it in '0'..'9' }) return null
                part.toInt()
            }
            if (suffix.any { it !in 'a'..'z' && it !in 'A'..'Z' && it !in '0'..'9' && it != '.' && it != '-' }) return null
            return AppVersion(numbers, suffix)
        }
    }
}

/** One downloadable file of a release. */
data class ReleaseAsset(
    val name: String,
    val sizeBytes: Long,
    /** The API address: works with and without an access token, and redirects to the file. */
    val apiUrl: String,
    /** Lower-case SHA-256 as reported by GitHub, when it reports one. */
    val sha256: String?,
)

data class ReleaseInfo(
    val tag: String,
    val version: AppVersion,
    val title: String,
    val notes: String,
    val publishedAt: String,
    val apk: ReleaseAsset,
)

/** The decisions of the in-app updater that don't need Android, so they can be tested. */
object UpdateRules {

    /** An APK smaller than this cannot be an app; larger than the cap is refused before downloading. */
    const val MIN_APK_BYTES = 1_000_000L
    const val MAX_APK_BYTES = 600L * 1024 * 1024

    private const val NOTES_LIMIT = 1500

    /** Whether [candidate] is a later version than the one installed ([installed] may carry a build suffix). */
    fun isNewer(installed: String, candidate: AppVersion): Boolean {
        val current = AppVersion.parse(installed) ?: return false
        // A debug build of the same number is the same release.
        val comparable = AppVersion.parse(installed.substringBefore("-debug")) ?: current
        return candidate > comparable
    }

    /**
     * The one APK of a release that is meant for installing. Debug and unsigned builds are
     * never chosen; if several remain, the one named for this version wins, and an ambiguous
     * release yields nothing rather than a guess.
     */
    fun pickApk(assets: List<ReleaseAsset>, version: AppVersion): ReleaseAsset? {
        val candidates = assets.filter { asset ->
            val name = asset.name.lowercase()
            name.endsWith(".apk") && "debug" !in name && "unsigned" !in name && asset.sizeBytes in MIN_APK_BYTES..MAX_APK_BYTES
        }
        if (candidates.size <= 1) return candidates.firstOrNull()
        val named = candidates.filter { version.toString() in it.name }
        return named.singleOrNull()
    }

    /** `sha256:<hex>` as GitHub writes it, or a bare hex string; null when absent or malformed. */
    fun digestOf(text: String?): String? {
        val hex = text?.trim()?.lowercase()?.removePrefix("sha256:") ?: return null
        return hex.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
    }

    /**
     * Whether [url] may be contacted by the updater: HTTPS to GitHub or the hosts GitHub serves
     * release files from, on the default port and without embedded credentials.
     */
    fun isTrustedUrl(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (uri.userInfo != null || (uri.port != -1 && uri.port != 443)) return false
        val host = uri.host?.lowercase() ?: return false
        return host == "api.github.com" || host == "github.com" || host.endsWith(".githubusercontent.com")
    }

    /**
     * The new file must be signed by exactly the keys that signed the installed app, so an
     * update can never switch who controls the app. Digests are hex SHA-256 of each certificate.
     */
    fun sameSigners(installed: Set<String>, candidate: Set<String>): Boolean =
        installed.isNotEmpty() && installed.map { it.lowercase() }.toSet() == candidate.map { it.lowercase() }.toSet()

    private val TOKEN_FORMAT = Regex("[A-Za-z0-9_-]{20,255}")

    /**
     * Whether [text] could be a GitHub access token. The text goes into an HTTP header, so
     * anything with spaces, line breaks or other punctuation is refused outright.
     */
    fun isPlausibleToken(text: String): Boolean = TOKEN_FORMAT.matches(text)

    /** Release notes shortened to a screenful, cut at a line end. */
    fun shortNotes(body: String?): String {
        val text = body.orEmpty().replace("\r\n", "\n").replace('\r', '\n').trim()
        if (text.length <= NOTES_LIMIT) return text
        val cut = text.lastIndexOf('\n', NOTES_LIMIT).takeIf { it > NOTES_LIMIT / 2 } ?: NOTES_LIMIT
        return text.substring(0, cut).trimEnd() + "\n…"
    }
}
