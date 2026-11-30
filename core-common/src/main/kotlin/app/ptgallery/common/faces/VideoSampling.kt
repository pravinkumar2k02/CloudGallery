package app.ptgallery.common.faces

/** A bounded number of representative frames; never every frame. */
object VideoSampling {
    const val MIN_INTERVAL_MS = 3_000L
    const val MAX_FRAMES = 20

    /** Two detections within one video at least this similar are treated as the same sighting. */
    const val SAME_SIGHTING_SIMILARITY = 0.75f

    fun frameTimesMs(durationMs: Long): List<Long> {
        if (durationMs <= 0) return listOf(0)
        val interval = maxOf(MIN_INTERVAL_MS, durationMs / MAX_FRAMES)
        val first = minOf(1_000L, durationMs / 2)
        return generateSequence(first) { it + interval }.takeWhile { it < durationMs }.take(MAX_FRAMES).toList()
    }
}
