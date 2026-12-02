package app.ptgallery.ui.common

import app.ptgallery.common.gallery.TimelineGrouping
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

object Formats {
    fun bytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var value = bytes / 1024.0
        var unit = 0
        while (value >= 1024 && unit < units.lastIndex) {
            value /= 1024
            unit++
        }
        return String.format(Locale.getDefault(), if (value < 10) "%.1f %s" else "%.0f %s", value, units[unit])
    }

    /** "1 item" or "3 items". */
    fun counted(count: Int, one: String, many: String = "${one}s"): String =
        if (count == 1) "1 $one" else "$count $many"

    fun duration(ms: Long): String {
        val total = ms / 1000
        val hours = total / 3600
        val minutes = (total % 3600) / 60
        val seconds = total % 60
        return if (hours > 0) {
            String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.ROOT, "%d:%02d", minutes, seconds)
        }
    }

    fun waitTime(seconds: Long): String = when {
        seconds < 90 -> "$seconds seconds"
        seconds < 5400 -> "${(seconds + 59) / 60} minutes"
        else -> "${(seconds + 3599) / 3600} hours"
    }

    fun dateTime(ms: Long): String = if (ms <= 0) {
        "Never"
    } else {
        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
            .format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))
    }

    /** Such as "Mar 2026". */
    fun monthOf(timeMs: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        DateTimeFormatter.ofPattern("LLL yyyy").format(Instant.ofEpochMilli(timeMs).atZone(zone))

    fun sectionTitle(start: LocalDate, grouping: TimelineGrouping, today: LocalDate = LocalDate.now()): String =
        when (grouping) {
            TimelineGrouping.DAY -> when (start) {
                today -> "Today"
                today.minusDays(1) -> "Yesterday"
                else -> DateTimeFormatter.ofPattern(
                    if (start.year == today.year) "EEE, d MMM" else "EEE, d MMM yyyy",
                ).format(start)
            }

            TimelineGrouping.MONTH -> DateTimeFormatter.ofPattern("LLLL yyyy").format(start)
            TimelineGrouping.YEAR -> start.year.toString()
        }
}
