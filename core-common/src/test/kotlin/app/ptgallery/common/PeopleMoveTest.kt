package app.ptgallery.common

import app.ptgallery.common.faces.FaceRejection
import app.ptgallery.common.faces.FaceState
import app.ptgallery.common.faces.PeopleEditor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** "Not this person", followed by saying who it is. */
class PeopleMoveTest {
    private val faces = listOf(FaceState(1, 10, false), FaceState(2, 10, false), FaceState(3, 20, false))

    @Test fun `moved faces join the chosen person and are remembered as not the old one`() {
        val change = PeopleEditor.move(10, 20, setOf(1), faces)

        assertEquals(listOf(FaceState(1, 20, true)), change.faceUpdates)
        assertEquals(setOf(FaceRejection(1, 10)), change.newRejections)
        assertEquals("an earlier \"not them\" is overruled", setOf(FaceRejection(1, 20)), change.clearedRejections)
        assertTrue(change.deletedPersonIds.isEmpty())
    }

    @Test fun `a group left without faces is deleted`() {
        assertEquals(setOf(10L), PeopleEditor.move(10, 20, setOf(1, 2), faces).deletedPersonIds)
    }

    @Test fun `only faces of the group can be moved, and only elsewhere`() {
        assertThrows(IllegalArgumentException::class.java) { PeopleEditor.move(10, 10, setOf(1), faces) }
        assertThrows(IllegalArgumentException::class.java) { PeopleEditor.move(10, 20, setOf(3), faces) }
    }
}
