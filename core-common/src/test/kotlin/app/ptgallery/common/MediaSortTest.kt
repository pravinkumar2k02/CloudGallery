package app.ptgallery.common

import app.ptgallery.common.gallery.MediaSort
import org.junit.Assert.assertEquals
import org.junit.Test

class MediaSortTest {
    private data class Item(val id: String, val takenAt: Long, val size: Long, val name: String, val duration: Long)

    private val items = listOf(
        Item("a", takenAt = 100, size = 50, name = "beach.jpg", duration = 9),
        Item("b", takenAt = 300, size = 10, name = "Apple.jpg", duration = 3),
        Item("c", takenAt = 200, size = 50, name = "cat.jpg", duration = 6),
    )

    private fun order(sort: MediaSort) =
        sort.sort(items, { it.takenAt }, { it.size }, { it.name }, { it.duration }, { it.id }).joinToString("") { it.id }

    @Test fun `each order sorts by its own value, with equal values newest first`() {
        assertEquals("bca", order(MediaSort.NEWEST))
        assertEquals("acb", order(MediaSort.OLDEST))
        assertEquals("cab", order(MediaSort.LARGEST)) // a and c are the same size: c is newer.
        assertEquals("bca", order(MediaSort.SMALLEST))
        assertEquals("bac", order(MediaSort.NAME_A_TO_Z)) // Capital letters don't come first.
        assertEquals("cab", order(MediaSort.NAME_Z_TO_A))
        assertEquals("acb", order(MediaSort.LONGEST))
        assertEquals("bca", order(MediaSort.SHORTEST))
    }
}
