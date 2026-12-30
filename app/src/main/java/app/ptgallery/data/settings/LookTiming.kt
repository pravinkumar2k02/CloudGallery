package app.ptgallery.data.settings

import kotlin.math.roundToLong

/** Units a waiting time can be entered in. */
enum class TimingUnit(val seconds: Long, val singular: String, val plural: String) {
    SECONDS(1, "second", "seconds"),
    MINUTES(60, "minute", "minutes"),
    HOURS(3_600, "hour", "hours"),
}

/** The shortest and longest wait that makes sense for one timing, and what it is before the user changes it. */
class TimingRange(
    val minSeconds: Long,
    val maxSeconds: Long,
    val defaultSeconds: Long,
    /** The units offered, smallest first. */
    val units: List<TimingUnit>,
    /** Quick choices shown as chips. */
    val presets: List<Long>,
)

enum class TimingProblem { EMPTY, NOT_A_NUMBER, TOO_SMALL, TOO_LARGE }

sealed interface TimingInput {
    data class Valid(val seconds: Long) : TimingInput
    data class Invalid(val problem: TimingProblem) : TimingInput
}

/**
 * How often the phone looks in the backup chat for files that were added from elsewhere (the Windows
 * program's upload): while the app is on screen, and while it is closed.
 */
object LookTiming {
    private val PLAIN_NUMBER = Regex("""\d+\.?\d*|\.\d+""")

    /**
     * On screen. Never shorter than ten seconds, which is the finder's own pause between looks and keeps the
     * requests to Telegram at a polite rate. Nothing is lost by waiting longer; files are listed at the next look.
     */
    val OPEN = TimingRange(
        minSeconds = 10, maxSeconds = 3_600, defaultSeconds = 15,
        units = listOf(TimingUnit.SECONDS, TimingUnit.MINUTES),
        presets = listOf(10, 15, 30, 60, 300),
    )

    /** Closed. Android does not run a repeating job more often than every 15 minutes. */
    val CLOSED = TimingRange(
        minSeconds = 15 * 60L, maxSeconds = 7 * 24 * 3_600L, defaultSeconds = 3_600,
        units = listOf(TimingUnit.MINUTES, TimingUnit.HOURS),
        presets = listOf(15 * 60L, 30 * 60L, 3_600L, 3 * 3_600L, 6 * 3_600L, 24 * 3_600L),
    )

    /** Reads what was typed, e.g. "90" with [TimingUnit.SECONDS] or "1.5" with [TimingUnit.HOURS]. */
    fun parse(text: String, unit: TimingUnit, range: TimingRange): TimingInput {
        val trimmed = text.trim().replace(',', '.')
        if (trimmed.isEmpty()) return TimingInput.Invalid(TimingProblem.EMPTY)
        // Plain decimals only: Kotlin would also accept "1e3", "5d" and "0x10".
        val number = trimmed.takeIf { PLAIN_NUMBER.matches(it) }?.toDoubleOrNull()?.takeIf { it.isFinite() }
            ?: return TimingInput.Invalid(TimingProblem.NOT_A_NUMBER)
        val seconds = (number * unit.seconds).roundToLong()
        return when {
            seconds < range.minSeconds -> TimingInput.Invalid(TimingProblem.TOO_SMALL)
            seconds > range.maxSeconds -> TimingInput.Invalid(TimingProblem.TOO_LARGE)
            else -> TimingInput.Valid(seconds)
        }
    }

    /** The unit and number to show for a saved value: the largest offered unit that divides it evenly. */
    fun entryFor(seconds: Long, range: TimingRange): Pair<String, TimingUnit> {
        val unit = range.units.lastOrNull { seconds % it.seconds == 0L && seconds >= it.seconds } ?: range.units.first()
        val amount = seconds.toDouble() / unit.seconds
        val shown = if (amount == amount.toLong().toDouble()) {
            amount.toLong().toString()
        } else {
            "%.2f".format(java.util.Locale.ROOT, amount).trimEnd('0').trimEnd('.')
        }
        return shown to unit
    }

    /** "15 seconds", "1 minute", "90 minutes", "3 hours". */
    fun describe(seconds: Long): String {
        val unit = when {
            seconds % TimingUnit.HOURS.seconds == 0L && seconds >= TimingUnit.HOURS.seconds -> TimingUnit.HOURS
            seconds % TimingUnit.MINUTES.seconds == 0L && seconds >= TimingUnit.MINUTES.seconds -> TimingUnit.MINUTES
            else -> TimingUnit.SECONDS
        }
        val amount = seconds / unit.seconds
        return "$amount ${if (amount == 1L) unit.singular else unit.plural}"
    }

    /** A saved value brought into range, so a damaged or old settings file can never make the look race or stall. */
    fun clamp(seconds: Long, range: TimingRange): Long = seconds.coerceIn(range.minSeconds, range.maxSeconds)
}
