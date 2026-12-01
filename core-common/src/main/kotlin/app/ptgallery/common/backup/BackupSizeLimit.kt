package app.ptgallery.common.backup

import java.math.BigDecimal
import java.math.RoundingMode
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

/** Binary units, used consistently: 1 MB = 1,048,576 bytes and 1 GB = 1,073,741,824 bytes. */
enum class SizeUnit(val bytes: Long) {
    MB(1_048_576L),
    GB(1_073_741_824L),
}

enum class SizeLimitProblem { EMPTY, NOT_A_NUMBER, NOT_POSITIVE, TOO_LARGE }

sealed interface SizeLimitInput {
    data class Valid(val bytes: Long) : SizeLimitInput
    data class Invalid(val problem: SizeLimitProblem) : SizeLimitInput
}

enum class SizeEligibility { ELIGIBLE, EXCEEDS_LIMIT, UNKNOWN_SIZE }

/**
 * The maximum size of a file that may be backed up. The rule is inclusive: a file is eligible
 * when its size is less than or equal to the limit. All sizes are Long byte counts.
 */
object BackupSizeLimit {
    /** The stored value meaning "no limit", which is the default. */
    const val NO_LIMIT = 0L

    /** The size reported for a file whose real size can't be determined. */
    const val UNKNOWN_SIZE = -1L

    /**
     * 1 TiB. Far above any phone file, and still within what the upload format supports even
     * if Telegram forced the smallest part size (4 MiB, up to a million parts).
     */
    val MAX_BYTES: Long = 1024 * SizeUnit.GB.bytes

    val PRESETS: List<Long> = listOf(
        25 * SizeUnit.MB.bytes,
        100 * SizeUnit.MB.bytes,
        500 * SizeUnit.MB.bytes,
        1 * SizeUnit.GB.bytes,
        2 * SizeUnit.GB.bytes,
    )

    /** Digits with at most one decimal separator ("." or ","). No signs, exponents or words. */
    private val NUMBER = Regex("(\\d+([.,]\\d*)?)|([.,]\\d+)")
    private const val MAX_INPUT_LENGTH = 24

    /** Turns what the user typed into bytes, rounding down so the limit is never exceeded. */
    fun parse(text: String, unit: SizeUnit): SizeLimitInput {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return SizeLimitInput.Invalid(SizeLimitProblem.EMPTY)
        if (trimmed.startsWith("-") && NUMBER.matches(trimmed.drop(1))) {
            return SizeLimitInput.Invalid(SizeLimitProblem.NOT_POSITIVE)
        }
        if (!NUMBER.matches(trimmed)) return SizeLimitInput.Invalid(SizeLimitProblem.NOT_A_NUMBER)
        if (trimmed.length > MAX_INPUT_LENGTH) return SizeLimitInput.Invalid(SizeLimitProblem.TOO_LARGE)
        val bytes = BigDecimal(trimmed.replace(',', '.'))
            .multiply(BigDecimal.valueOf(unit.bytes))
            .setScale(0, RoundingMode.DOWN)
        return when {
            // Compared as BigDecimal first, so no conversion can overflow a Long.
            bytes > BigDecimal.valueOf(MAX_BYTES) -> SizeLimitInput.Invalid(SizeLimitProblem.TOO_LARGE)
            bytes.signum() <= 0 -> SizeLimitInput.Invalid(SizeLimitProblem.NOT_POSITIVE)
            else -> SizeLimitInput.Valid(bytes.longValueExact())
        }
    }

    /** Whether a stored value is acceptable as a limit (or means no limit). */
    fun isAcceptable(limitBytes: Long): Boolean = limitBytes == NO_LIMIT || limitBytes in 1..MAX_BYTES

    /**
     * An unknown or invalid size is never uploaded silently, with or without a limit. Otherwise
     * a file is eligible when it is no larger than the limit.
     */
    fun evaluate(sizeBytes: Long, limitBytes: Long): SizeEligibility = when {
        sizeBytes <= 0 -> SizeEligibility.UNKNOWN_SIZE
        limitBytes <= NO_LIMIT -> SizeEligibility.ELIGIBLE
        sizeBytes <= limitBytes -> SizeEligibility.ELIGIBLE
        else -> SizeEligibility.EXCEEDS_LIMIT
    }

    /** The number and unit to put back in the editor: GB when exact to two decimals of a GB. */
    fun editableValue(limitBytes: Long, locale: Locale = Locale.getDefault()): Pair<String, SizeUnit> {
        // Cannot overflow: limits are at most 2^40 bytes.
        val wholeGigabytes = limitBytes >= SizeUnit.GB.bytes && (limitBytes * 100) % SizeUnit.GB.bytes == 0L
        val unit = if (wholeGigabytes) SizeUnit.GB else SizeUnit.MB
        return number(limitBytes, unit.bytes, 6, locale) to unit
    }

    /** "100 MB", "1.5 GB"; with up to two decimals. */
    fun describe(bytes: Long, locale: Locale = Locale.getDefault()): String = when {
        bytes < 0 -> "Unknown size"
        bytes >= SizeUnit.GB.bytes -> "${number(bytes, SizeUnit.GB.bytes, 2, locale)} GB"
        bytes >= SizeUnit.MB.bytes -> "${number(bytes, SizeUnit.MB.bytes, 2, locale)} MB"
        bytes >= 1024 -> "${number(bytes, 1024, 2, locale)} KB"
        else -> "$bytes B"
    }

    /**
     * The size of a skipped file next to the limit. When both round to the same text, exact byte
     * counts are added so that "100 MB is over 100 MB" never appears.
     */
    fun compare(sizeBytes: Long, limitBytes: Long, locale: Locale = Locale.getDefault()): Pair<String, String> {
        val size = describe(sizeBytes, locale)
        val limit = describe(limitBytes, locale)
        if (size != limit || sizeBytes == limitBytes) return size to limit
        val exact = DecimalFormat("#,##0", DecimalFormatSymbols.getInstance(locale))
        return "$size (${exact.format(sizeBytes)} bytes)" to "$limit (${exact.format(limitBytes)} bytes)"
    }

    private fun number(bytes: Long, unitBytes: Long, decimals: Int, locale: Locale): String {
        val value = BigDecimal.valueOf(bytes).divide(BigDecimal.valueOf(unitBytes), decimals, RoundingMode.DOWN)
        val pattern = "0." + "#".repeat(decimals)
        return DecimalFormat(pattern, DecimalFormatSymbols.getInstance(locale)).format(value)
    }
}
