package app.ptgallery.common.security

/**
 * Defence in depth for diagnostics. Call sites are written not to pass secrets at all;
 * this removes anything secret-shaped that slips through.
 */
object LogRedactor {
    private const val MASK = "[redacted]"

    private val rules: List<Pair<Regex, String>> = listOf(
        // key=value / key: value pairs with sensitive keys
        Regex(
            "(?i)\\b(pass(?:word|phrase)?|code|secret|token|api[_-]?hash|api[_-]?id|recovery[_ -]?key|key|phone)" +
                "\\b\\s*[=:]\\s*(\"[^\"]*\"|\\S+)",
        ) to "$1=$MASK",
        Regex("content://\\S+") to MASK,
        Regex("(?:file://)?/(?:storage|sdcard|data|mnt)/\\S+") to MASK,
        Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}") to MASK,
        // recovery key groups
        Regex("\\b(?:[0-9A-HJKMNP-TV-Z]{4}-){3,}[0-9A-HJKMNP-TV-Z]{4}\\b") to MASK,
        // long hex (api hash, keys, ids) and base64-like material
        Regex("\\b[0-9a-fA-F]{16,}\\b") to MASK,
        Regex("(?<![A-Za-z0-9+/_-])(?=[A-Za-z0-9+/_-]*\\d)(?=[A-Za-z0-9+/_-]*[a-z])[A-Za-z0-9+/_-]{24,}={0,2}") to MASK,
        // phone numbers and numeric login codes
        Regex("\\+\\d[\\d ()-]{6,}\\d") to MASK,
        Regex("\\b\\d{5,}\\b") to MASK,
        Regex("(?i)\\S+\\.(?:jpe?g|png|heic|heif|webp|gif|dng|mp4|mov|mkv|webm|3gp)\\b") to MASK,
    )

    fun redact(message: String): String =
        rules.fold(message) { text, (pattern, replacement) -> pattern.replace(text, replacement) }
}
