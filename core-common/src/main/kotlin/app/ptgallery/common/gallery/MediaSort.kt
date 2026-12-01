package app.ptgallery.common.gallery

/** How a grid of photos and videos is ordered. Equal values are shown newest first. */
enum class MediaSort(
    /** Whether the grid can be split into date sections. */
    val byDate: Boolean = false,
    /** Only offered where everything shown is a video. */
    val videosOnly: Boolean = false,
) {
    NEWEST(byDate = true),
    OLDEST(byDate = true),
    LARGEST,
    SMALLEST,
    NAME_A_TO_Z,
    NAME_Z_TO_A,
    LONGEST(videosOnly = true),
    SHORTEST(videosOnly = true),
    ;

    fun <T> sort(
        items: List<T>,
        takenAt: (T) -> Long,
        size: (T) -> Long,
        name: (T) -> String,
        duration: (T) -> Long,
        id: (T) -> String,
    ): List<T> {
        // The id makes the order stable, so a grid and the viewer opened from it always agree.
        val newestFirst = compareByDescending<T> { takenAt(it) }.thenBy { id(it) }
        val order: Comparator<T> = when (this) {
            NEWEST -> newestFirst
            OLDEST -> compareBy<T> { takenAt(it) }.thenBy { id(it) }
            LARGEST -> compareByDescending<T> { size(it) }.then(newestFirst)
            SMALLEST -> compareBy<T> { size(it) }.then(newestFirst)
            NAME_A_TO_Z -> compareBy<T, String>(String.CASE_INSENSITIVE_ORDER) { name(it) }.then(newestFirst)
            NAME_Z_TO_A -> compareByDescending<T, String>(String.CASE_INSENSITIVE_ORDER) { name(it) }.then(newestFirst)
            LONGEST -> compareByDescending<T> { duration(it) }.then(newestFirst)
            SHORTEST -> compareBy<T> { duration(it) }.then(newestFirst)
        }
        return items.sortedWith(order)
    }
}
