package app.ptgallery.common

import app.ptgallery.common.faces.ClusterFace
import app.ptgallery.common.faces.Embeddings
import app.ptgallery.common.faces.FaceAlignment
import app.ptgallery.common.faces.FaceClusterer
import app.ptgallery.common.faces.FaceLandmarks
import app.ptgallery.common.faces.FaceQualityInput
import app.ptgallery.common.faces.FaceQualityPolicy
import app.ptgallery.common.faces.FaceRejectReason
import app.ptgallery.common.faces.FaceRejection
import app.ptgallery.common.faces.FaceState
import app.ptgallery.common.faces.PeopleEditor
import app.ptgallery.common.faces.PersonState
import app.ptgallery.common.faces.Point
import app.ptgallery.common.faces.Sharpness
import app.ptgallery.common.gallery.BackupFilter
import app.ptgallery.common.gallery.SearchCriteria
import app.ptgallery.common.gallery.SearchEngine
import app.ptgallery.common.gallery.SearchableMedia
import app.ptgallery.common.gallery.TimelineGrouper
import app.ptgallery.common.gallery.TimelineGrouping
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.model.MediaKind
import app.ptgallery.common.security.LockPolicy
import app.ptgallery.common.security.LockTimeout
import app.ptgallery.common.security.LogRedactor
import app.ptgallery.common.security.PassphraseProblem
import app.ptgallery.common.security.PassphraseStrength
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FaceClusteringTest {
    private val random = Random(11)

    /** Noisy copies of one direction per identity; identities are near-orthogonal in 64-D. */
    private fun identity(): FloatArray = Embeddings.l2Normalize(FloatArray(64) { random.nextFloat() - 0.5f })

    private fun sample(base: FloatArray, noise: Float = 0.03f) =
        Embeddings.l2Normalize(FloatArray(base.size) { base[it] + (random.nextFloat() - 0.5f) * noise })

    private fun face(id: Long, vector: FloatArray, person: Long? = null, frame: String = "m$id", rejected: Set<Long> = emptySet()) =
        ClusterFace(id, vector, frame, person, rejected)

    @Test fun `separate identities form separate groups and singletons stay unassigned`() {
        val a = identity()
        val b = identity()
        val faces = (1L..6L).map { face(it, sample(a)) } + (7L..9L).map { face(it, sample(b)) } + face(10, identity())
        val result = FaceClusterer().cluster(faces.shuffled(random))
        assertTrue(result.assignments.isEmpty())
        assertEquals(setOf((1L..6L).toSet(), (7L..9L).toSet()), result.newGroups.map { it.toSet() }.toSet())
    }

    @Test fun `new faces join existing people and never move assigned faces`() {
        val a = identity()
        val result = FaceClusterer().cluster(listOf(face(1, sample(a), person = 100), face(2, sample(a)), face(3, identity(), person = 200)))
        assertEquals(mapOf(2L to 100L), result.assignments)
    }

    @Test fun `a user rejection is respected by automatic clustering`() {
        val a = identity()
        val result = FaceClusterer().cluster(listOf(face(1, sample(a), person = 100), face(2, sample(a), rejected = setOf(100L))))
        assertTrue(result.assignments.isEmpty())
    }

    @Test fun `two faces in the same frame are never grouped together`() {
        val a = identity()
        val joined = FaceClusterer().cluster(listOf(face(1, sample(a), person = 100, frame = "photo"), face(2, sample(a), frame = "photo")))
        assertTrue(joined.assignments.isEmpty())
        val fresh = FaceClusterer().cluster(listOf(face(1, sample(a), frame = "photo"), face(2, sample(a), frame = "photo")))
        assertTrue(fresh.newGroups.isEmpty())
    }

    @Test fun `average linkage does not chain dissimilar faces together`() {
        // Unit vectors 40 degrees apart: neighbours are similar (0.77), ends are not (-0.5).
        val chain = (0..3).map { i ->
            val angle = Math.toRadians(40.0 * i)
            face(i.toLong(), floatArrayOf(cos(angle).toFloat(), sin(angle).toFloat()))
        }
        val result = FaceClusterer(threshold = 0.7f).cluster(chain)
        assertTrue(result.newGroups.all { it.size < 4 })
    }

    private val people = listOf(PersonState(1, null, false), PersonState(2, "Ana", false))
    private val states = listOf(
        FaceState(10, 1, false), FaceState(11, 1, false), FaceState(12, 2, false), FaceState(13, 2, false),
    )

    @Test fun `merge moves faces keeps a name and marks them user assigned`() {
        val change = PeopleEditor.merge(people[0], listOf(people[1]), states)
        assertEquals(setOf(FaceState(12, 1, true), FaceState(13, 1, true)), change.faceUpdates.toSet())
        assertEquals(setOf(2L), change.deletedPersonIds)
        assertEquals(mapOf(1L to "Ana"), change.renamed)
        val named = PeopleEditor.merge(people[1], listOf(people[0]), states)
        assertTrue(named.renamed.isEmpty())
    }

    @Test fun `split creates a new group and remembers the correction`() {
        val change = PeopleEditor.split(personId = 1, newPersonId = 9, faceIds = setOf(11L), faces = states)
        assertEquals(listOf(FaceState(11, 9, true)), change.faceUpdates)
        assertEquals(setOf(FaceRejection(11, 1)), change.newRejections)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `splitting a whole group is refused`() {
        PeopleEditor.split(1, 9, setOf(10L, 11L), states)
    }

    @Test fun `removing faces records a rejection and deletes an emptied group`() {
        val one = PeopleEditor.removeFaces(1, setOf(10L), states)
        assertEquals(listOf(FaceState(10, null, false)), one.faceUpdates)
        assertTrue(one.deletedPersonIds.isEmpty())
        assertEquals(setOf(1L), PeopleEditor.removeFaces(1, setOf(10L, 11L), states).deletedPersonIds)
    }

    @Test fun `alignment recovers a known rotation scale and translation`() {
        val template = listOf(Point(38.2946f, 51.6963f), Point(73.5318f, 51.5014f), Point(56.0252f, 71.7366f))
        val angle = 0.4
        fun distort(p: Point) = Point(
            (3 * (cos(angle) * p.x - sin(angle) * p.y)).toFloat() + 200f,
            (3 * (sin(angle) * p.x + cos(angle) * p.y)).toFloat() + 90f,
        )
        val source = template.map(::distort)
        val transform = FaceAlignment.transformFor(FaceLandmarks(source[0], source[1], source[2]))
        source.zip(template).forEach { (from, expected) ->
            val mapped = transform.map(from)
            assertTrue(abs(mapped.x - expected.x) < 0.01f && abs(mapped.y - expected.y) < 0.01f)
        }
    }

    @Test fun `quality policy filters small turned occluded and blurred faces`() {
        val policy = FaceQualityPolicy()
        val good = FaceQualityInput(200, 5f, 0f, true, true, true, 120.0)
        assertNull(policy.reject(good))
        assertEquals(FaceRejectReason.TOO_SMALL, policy.reject(good.copy(boxMinSidePx = 20)))
        assertEquals(FaceRejectReason.TURNED_AWAY, policy.reject(good.copy(yawDegrees = -70f)))
        assertEquals(FaceRejectReason.OCCLUDED, policy.reject(good.copy(hasMouth = false)))
        assertEquals(FaceRejectReason.BLURRY, policy.reject(good.copy(sharpness = 2.0)))
    }

    @Test fun `laplacian variance separates flat from detailed images`() {
        val flat = IntArray(100) { 128 }
        val checker = IntArray(100) { if ((it / 10 + it % 10) % 2 == 0) 0 else 255 }
        assertEquals(0.0, Sharpness.laplacianVariance(flat, 10, 10), 0.001)
        assertTrue(Sharpness.laplacianVariance(checker, 10, 10) > 1000)
    }
}

class GalleryLogicTest {
    private val utc = ZoneOffset.UTC
    private fun at(date: String) = LocalDate.parse(date).atTime(12, 0).toInstant(utc).toEpochMilli()

    @Test fun `timeline groups by day month and year in order`() {
        val items = listOf(at("2026-03-02"), at("2026-03-01"), at("2026-01-15"), at("2025-12-31"))
        assertEquals(4, TimelineGrouper.group(items, TimelineGrouping.DAY, utc) { it }.size)
        val months = TimelineGrouper.group(items, TimelineGrouping.MONTH, utc) { it }
        assertEquals(listOf("2026-03-01", "2026-01-01", "2025-12-01"), months.map { it.start.toString() })
        assertEquals(2, months.first().items.size)
        assertEquals(listOf(3, 1), TimelineGrouper.group(items, TimelineGrouping.YEAR, utc) { it }.map { it.items.size })
    }

    private val media = SearchableMedia(
        "k", "VID_beach.mp4", MediaKind.VIDEO, at("2026-02-10"), "b1", "Holiday", "DCIM/Camera/",
        favorite = true, status = BackupStatus.FAILED_RETRYABLE, durationMs = 30_000, personNames = listOf("Ana"),
    )

    private fun matches(c: SearchCriteria) = SearchEngine.matches(media, c, utc)

    @Test fun `search combines every supported filter`() {
        assertTrue(matches(SearchCriteria()))
        assertTrue(matches(SearchCriteria(text = "ana")))
        assertTrue(matches(SearchCriteria(text = "holi", kind = MediaKind.VIDEO, favoritesOnly = true)))
        assertTrue(matches(SearchCriteria(person = "ANA", albumId = "b1", folder = "camera")))
        assertTrue(matches(SearchCriteria(from = LocalDate.parse("2026-02-10"), to = LocalDate.parse("2026-02-10"))))
        assertFalse(matches(SearchCriteria(to = LocalDate.parse("2026-02-09"))))
        assertTrue(matches(SearchCriteria(backup = BackupFilter.FAILED)))
        assertTrue(matches(SearchCriteria(backup = BackupFilter.NOT_BACKED_UP)))
        assertFalse(matches(SearchCriteria(backup = BackupFilter.BACKED_UP)))
        assertTrue(matches(SearchCriteria(minDurationMs = 10_000, maxDurationMs = 60_000)))
        assertFalse(matches(SearchCriteria(minDurationMs = 60_000)))
        assertFalse(matches(SearchCriteria(text = "mountain")))
    }
}

class PrivacyLogicTest {
    private fun locks(timeout: LockTimeout, away: Long, system: Boolean = false) =
        LockPolicy.shouldLockOnReturn(true, timeout, 1_000, 1_000 + away, system)

    @Test fun `lock timeouts are honoured`() {
        assertTrue(locks(LockTimeout.IMMEDIATELY, 1, system = true))
        assertTrue(locks(LockTimeout.ON_BACKGROUND, 1))
        assertFalse(locks(LockTimeout.ON_BACKGROUND, 5_000, system = true))
        assertTrue(locks(LockTimeout.ON_BACKGROUND, LockPolicy.EXTERNAL_SCREEN_ALLOWANCE_MS + 1, system = true))
        assertFalse(locks(LockTimeout.AFTER_1_MINUTE, 59_999))
        assertTrue(locks(LockTimeout.AFTER_1_MINUTE, 60_000))
        assertFalse(locks(LockTimeout.AFTER_5_MINUTES, 299_999))
        assertTrue(locks(LockTimeout.AFTER_15_MINUTES, 900_000))
        assertTrue("clock anomaly fails closed", locks(LockTimeout.AFTER_15_MINUTES, -5))
        assertFalse(LockPolicy.shouldLockOnReturn(false, LockTimeout.IMMEDIATELY, 0, 10, false))
    }

    @Test fun `sensitive values are redacted from log text`() {
        val secrets = listOf(
            "+49 151 23456789", "54321", "hunter2hunter2", "0123456789abcdef0123456789abcdef",
            "content://media/external/images/12", "/storage/emulated/0/DCIM/Camera/me.jpg",
            "someone@example.org", "IMG_20240101.jpg", "ABCD-EFGH-JKMN-PQRS-TVWX-YZ01",
            "dGhpcyBpcyBhIHNlY3JldCBrZXkgbWF0ZXJpYWwx",
        )
        val message = "phone ${secrets[0]} login ${secrets[1]} password=${secrets[2]} api_hash: ${secrets[3]} " +
            "uri ${secrets[4]} path ${secrets[5]} mail ${secrets[6]} file ${secrets[7]} rk ${secrets[8]} blob ${secrets[9]}"
        val redacted = LogRedactor.redact(message)
        secrets.forEach { assertFalse("leaked $it in $redacted", redacted.contains(it)) }
    }

    @Test fun `ordinary diagnostic text is preserved`() {
        val text = "Upload failed with code TG_FLOOD_WAIT after 3 attempts"
        assertEquals(text, LogRedactor.redact(text))
    }

    @Test fun `passphrase strength rejects weak choices`() {
        assertTrue(PassphraseProblem.TOO_SHORT in PassphraseStrength.assess("Ab1!xyz").problems)
        assertTrue(PassphraseProblem.TOO_REPETITIVE in PassphraseStrength.assess("aaaaaaaaaaaaaaaa").problems)
        assertTrue(PassphraseProblem.TOO_COMMON in PassphraseStrength.assess("Password12345!").problems)
        assertTrue(PassphraseProblem.TOO_SIMPLE in PassphraseStrength.assess("zxcvbnmasdfg").problems)
        assertTrue(PassphraseStrength.assess("lantern orbit pickle monsoon").acceptable)
        assertTrue(PassphraseStrength.assess("Vk7#pq2Lm!9x").acceptable)
    }
}
