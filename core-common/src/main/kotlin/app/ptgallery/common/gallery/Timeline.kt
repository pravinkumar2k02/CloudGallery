package app.ptgallery.common.gallery

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

enum class TimelineGrouping { DAY, MONTH, YEAR }

/** [start] is the first day of the day/month/year that the section covers. */
data class TimelineSection<T>(val start: LocalDate, val items: List<T>)

object TimelineGrouper {
    /** [items] must already be sorted newest first; section order follows item order. */
    fun <T> group(
        items: List<T>,
        grouping: TimelineGrouping,
        zone: ZoneId,
        timeOf: (T) -> Long,
    ): List<TimelineSection<T>> {
        val sections = LinkedHashMap<LocalDate, MutableList<T>>()
        for (item in items) {
            val date = Instant.ofEpochMilli(timeOf(item)).atZone(zone).toLocalDate()
            val key = when (grouping) {
                TimelineGrouping.DAY -> date
                TimelineGrouping.MONTH -> date.withDayOfMonth(1)
                TimelineGrouping.YEAR -> date.withDayOfYear(1)
            }
            sections.getOrPut(key) { ArrayList() } += item
        }
        return sections.map { TimelineSection(it.key, it.value) }
    }
}
