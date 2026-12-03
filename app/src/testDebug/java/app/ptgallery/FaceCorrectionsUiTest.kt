package app.ptgallery

import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.core.app.ApplicationProvider
import app.ptgallery.data.db.FaceEmbeddingEntity
import app.ptgallery.data.db.MediaFaceCrossRef
import app.ptgallery.data.db.PersonClusterEntity
import app.ptgallery.faces.DetectedFace
import app.ptgallery.faces.FaceDetectorEngine
import app.ptgallery.faces.FaceEmbedder
import app.ptgallery.faces.FaceIndexer
import app.ptgallery.faces.FaceModelSpec
import app.ptgallery.faces.FrameDecoder
import app.ptgallery.faces.PeopleRepository
import app.ptgallery.faces.toBlob
import app.ptgallery.testing.Harness
import app.ptgallery.testing.content
import app.ptgallery.ui.people.FaceSettingsScreen
import app.ptgallery.ui.people.PeopleScreen
import app.ptgallery.ui.people.PeopleViewModel
import app.ptgallery.ui.people.PersonScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Correcting a wrong face, and choosing when faces are grouped, through the real screens. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h640dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FaceCorrectionsUiTest {
    @get:Rule(order = 0) val folder = TemporaryFolder()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<ComponentActivity>()

    private lateinit var app: Harness
    private lateinit var viewModel: PeopleViewModel
    private var ana = 0L
    private var ben = 0L
    private var wentBack = false

    private object NoFrames : FrameDecoder {
        override fun photo(uri: String): Bitmap? = null
    }

    private object NoDetector : FaceDetectorEngine {
        override suspend fun detect(upright: Bitmap) = emptyList<DetectedFace>()
        override fun close() = Unit
    }

    private object NoEmbedder : FaceEmbedder {
        override val model = FaceModelSpec("fake-model", "none", "", 112, 8)
        override fun embed(alignedFaces: List<Bitmap>) = emptyList<FloatArray>()
        override fun close() = Unit
    }

    private suspend fun person(name: String?, faces: Int, offset: Int): Long {
        val dao = app.database.faces()
        val id = dao.insertPerson(PersonClusterEntity(name = name, createdAtMs = 1))
        repeat(faces) { i ->
            val key = app.media.add("${offset + i}.jpg", content(100 + offset + i, offset + i))
            app.scanner.scan()
            val face = dao.insertEmbedding(
                FaceEmbeddingEntity(
                    mediaKey = key, frameTimeMs = -1, left = 0f, top = 0f, right = 1f, bottom = 1f, quality = 1f,
                    embedding = FloatArray(8) { 0.35f }.toBlob(), modelId = "fake-model",
                ),
            )
            dao.upsertRef(MediaFaceCrossRef(face, key, id))
        }
        return id
    }

    @Before fun setUp() = runBlocking {
        app = Harness(ApplicationProvider.getApplicationContext(), folder.root)
        app.settings.update { it.copy(faceGroupingEnabled = true, faceDisclosureAccepted = true) }
        ana = person("Ana", 3, 0)
        ben = person("Ben", 2, 10)
        val indexer = FaceIndexer(app.database, NoFrames, NoDetector, NoEmbedder, app.conditions, app.settings, Dispatchers.Default, { 1L })
        viewModel = PeopleViewModel(
            PeopleRepository(app.database, app.settings) { 1L }, indexer, app.settings, app.scheduler, app.database,
        )
    }

    @After fun tearDown() = app.close()

    private fun faceCount() = compose.onAllNodesWithContentDescription("Face in an item").fetchSemanticsNodes().size

    private fun membersOf(person: Long) = runBlocking { app.database.faces().refsForPerson(person).size }

    @Test fun `not this person asks who it is and moves the face there`() {
        compose.setContent {
            val state by viewModel.state.collectAsStateWithLifecycle()
            PersonScreen(viewModel, state, ana, {}, { wentBack = true })
        }
        compose.waitUntil(20_000) { faceCount() == 3 }
        compose.onAllNodesWithContentDescription("Face in an item")[0].performTouchInput { longClick() }
        compose.onNodeWithTag("not-this-person").performClick()

        compose.onNodeWithText("Who is this?").assertExists()
        compose.onNodeWithText("Someone new").assertExists()
        compose.onNodeWithText("Not sure").assertExists()
        assertEquals("nothing changes until a choice is made", 3, membersOf(ana))
        compose.onNodeWithTag("reassign-to-$ben").performScrollTo().performClick()

        compose.waitUntil(20_000) { membersOf(ben) == 3 && faceCount() == 2 }
        assertEquals(2, membersOf(ana))
        assertTrue(runBlocking { app.database.faces().refsForPerson(ben).any { it.userAssigned } })

        // Every face that's left: there's no new group to start, and the emptied one closes.
        compose.onAllNodesWithContentDescription("Face in an item")[0].performTouchInput { longClick() }
        compose.onAllNodesWithContentDescription("Face in an item")[1].performClick()
        compose.onNodeWithTag("not-this-person").performClick()
        compose.onNodeWithText("Who are these 2 faces?").assertExists()
        assertTrue(compose.onAllNodesWithText("Someone new").fetchSemanticsNodes().isEmpty())
        compose.onNodeWithTag("reassign-to-$ben").performScrollTo().performClick()

        // Reading the screen lets its pending work run.
        compose.waitUntil(20_000) { faceCount() == 0 && wentBack }
        assertEquals(5, membersOf(ben))
        assertEquals(listOf(ben), runBlocking { app.database.faces().people().map { it.personId } })
    }

    private fun groupIds() = runBlocking { app.database.faces().people().map { it.personId } }

    private fun showPerson(id: Long) = compose.setContent {
        val state by viewModel.state.collectAsStateWithLifecycle()
        PersonScreen(viewModel, state, id, {}, { wentBack = true })
    }

    @Test fun `a whole group merges into another from its own screen`() {
        showPerson(ana)
        compose.waitUntil(20_000) { faceCount() == 3 }
        compose.onNodeWithTag("merge-group").performClick()
        compose.onNodeWithTag("merge-into-$ben").performClick()
        compose.onNodeWithText("Merge with Ben?").assertExists()
        assertEquals("nothing changes before it is confirmed", 3, membersOf(ana))
        compose.onNodeWithTag("confirm-merge").performClick()

        compose.waitUntil(20_000) { faceCount() == 0 && wentBack }
        assertEquals(5, membersOf(ben))
        assertEquals(listOf(ben), groupIds())
    }

    @Test fun `a group is deleted from its own screen and the photos stay`() {
        showPerson(ana)
        compose.waitUntil(20_000) { faceCount() == 3 }
        compose.onNodeWithTag("delete-group").performClick()
        compose.onNodeWithText("Delete this group?").assertExists()
        compose.onNodeWithText("Delete").performClick()

        compose.waitUntil(20_000) { faceCount() == 0 && wentBack }
        assertEquals(listOf(ben), groupIds())
        assertEquals(5, runBlocking { app.database.localMedia().snapshot().size })
    }

    private fun tiles(description: String) = compose.onAllNodesWithContentDescription(description).fetchSemanticsNodes().size

    @Test fun `one long press in the list is enough to merge or delete a group`() {
        compose.setContent {
            val state by viewModel.state.collectAsStateWithLifecycle()
            PeopleScreen(viewModel, state, {}, {})
        }
        compose.waitUntil(20_000) { tiles("Ana, 3 photos") == 1 }
        compose.onNodeWithContentDescription("Ana, 3 photos").performTouchInput { longClick() }
        compose.onNodeWithTag("merge-selected").performClick()
        compose.onNodeWithTag("merge-into-$ben").performClick()
        compose.onNodeWithTag("confirm-merge").performClick()

        compose.waitUntil(20_000) { tiles("Ben, 5 photos") == 1 }
        assertEquals(listOf(ben), groupIds())

        compose.onNodeWithContentDescription("Ben, 5 photos").performTouchInput { longClick() }
        compose.onNodeWithTag("merge-selected").assertIsNotEnabled()
        compose.onNodeWithTag("delete-selected").performClick()
        compose.onNodeWithText("Delete").performClick()

        compose.waitUntil(20_000) { tiles("Ben, 5 photos") == 0 && groupIds().isEmpty() }
    }

    @Test fun `grouping with the app closed can be switched off`() {
        compose.setContent {
            val state by viewModel.state.collectAsStateWithLifecycle()
            FaceSettingsScreen(viewModel, state, {})
        }
        compose.waitUntil(20_000) { compose.onAllNodesWithText("Group by face").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("faces-while-closed").assertIsOn().performClick()

        compose.waitUntil(20_000) {
            compose.waitForIdle()
            runBlocking { !app.settings.current().faceGroupingWhileClosed }
        }
        compose.onNodeWithTag("faces-while-closed").assertIsOff()
        compose.onNodeWithTag("faces-allow-background").assertDoesNotExist()
        compose.onNodeWithText("Analyse only when the device is idle").performScrollTo().assertIsNotEnabled()
    }
}
