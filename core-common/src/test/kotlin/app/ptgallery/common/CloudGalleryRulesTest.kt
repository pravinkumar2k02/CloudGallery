package app.ptgallery.common

import app.ptgallery.common.backup.BackupSizeLimit
import app.ptgallery.common.backup.BackupStateMachine
import app.ptgallery.common.backup.SizeEligibility
import app.ptgallery.common.backup.SizeLimitInput
import app.ptgallery.common.backup.SizeLimitProblem
import app.ptgallery.common.backup.SizeUnit
import app.ptgallery.common.faces.FaceSourcePolicy
import app.ptgallery.common.gallery.BrowserSelection
import app.ptgallery.common.gallery.ItemAction
import app.ptgallery.common.gallery.ItemGesture
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.model.MediaKind
import app.ptgallery.common.model.RemoteAvailability
import app.ptgallery.common.recovery.LocalCopy
import app.ptgallery.common.recovery.RecoveryCategory
import app.ptgallery.common.recovery.RecoveryClassifier
import app.ptgallery.common.recovery.RecoveryNote
import app.ptgallery.common.recovery.RecoveryVerdict
import app.ptgallery.common.recovery.RepairAction
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudGalleryRulesTest {
    // Face grouping: still images only.

    @Test fun `jpeg png webp heic and heif photos may be analysed`() {
        listOf("image/jpeg", "image/png", "image/webp", "image/heic", "image/heif", "IMAGE/JPEG", "image/jpeg; q=1")
            .forEach { assertTrue(it, FaceSourcePolicy.isEligible(MediaKind.PHOTO, it)) }
    }

    @Test fun `mp4 mkv avi mov webm and every other video type are rejected`() {
        val videos = listOf(
            "video/mp4", "video/x-matroska", "video/avi", "video/x-msvideo", "video/quicktime", "video/webm",
            "video/3gpp", "video/anything-new",
        )
        videos.forEach {
            assertFalse(it, FaceSourcePolicy.isEligible(MediaKind.VIDEO, it))
            assertFalse("$it listed as a photo", FaceSourcePolicy.isEligible(MediaKind.PHOTO, it))
        }
        // The kind is checked too: a video row is never analysed, whatever its type claims.
        assertFalse(FaceSourcePolicy.isEligible(MediaKind.VIDEO, "image/jpeg"))
    }

    @Test fun `video addresses are recognised`() {
        assertTrue(FaceSourcePolicy.isVideoUri("content://media/external/video/media/12"))
        assertTrue(FaceSourcePolicy.isVideoUri("content://media/external_primary/video/media/12?x=1"))
        assertFalse(FaceSourcePolicy.isVideoUri("content://media/external/images/media/12"))
        assertTrue(FaceSourcePolicy.mayBeAnimated("image/gif"))
        assertFalse(FaceSourcePolicy.mayBeAnimated("image/jpeg"))
    }

    // The backup file-size limit.

    private val limit = 100 * SizeUnit.MB.bytes

    @Test fun `the limit is inclusive to the byte`() {
        assertEquals(SizeEligibility.ELIGIBLE, BackupSizeLimit.evaluate(limit - 1, limit))
        assertEquals(SizeEligibility.ELIGIBLE, BackupSizeLimit.evaluate(limit, limit))
        assertEquals(SizeEligibility.EXCEEDS_LIMIT, BackupSizeLimit.evaluate(limit + 1, limit))
    }

    @Test fun `no limit allows any known size and unknown sizes are never uploaded silently`() {
        assertEquals(SizeEligibility.ELIGIBLE, BackupSizeLimit.evaluate(Long.MAX_VALUE, BackupSizeLimit.NO_LIMIT))
        assertEquals(SizeEligibility.UNKNOWN_SIZE, BackupSizeLimit.evaluate(-1, BackupSizeLimit.NO_LIMIT))
        assertEquals(SizeEligibility.UNKNOWN_SIZE, BackupSizeLimit.evaluate(0, limit))
    }

    private fun problem(text: String, unit: SizeUnit = SizeUnit.MB) =
        (BackupSizeLimit.parse(text, unit) as? SizeLimitInput.Invalid)?.problem

    @Test fun `invalid input can never become a limit`() {
        assertEquals(SizeLimitProblem.EMPTY, problem("   "))
        listOf("abc", "NaN", "Infinity", "1e9", "0x10", "1.2.3", "10 MB", "+5", "--1")
            .forEach { assertEquals(it, SizeLimitProblem.NOT_A_NUMBER, problem(it)) }
        listOf("0", "0.0", "-5", "-0.5", "0.0000001")
            .forEach { assertEquals(it, SizeLimitProblem.NOT_POSITIVE, problem(it)) }
    }

    @Test fun `binary units convert exactly and large values neither overflow nor wrap`() {
        assertEquals(SizeLimitInput.Valid(1_048_576), BackupSizeLimit.parse("1", SizeUnit.MB))
        assertEquals(SizeLimitInput.Valid(1_073_741_824), BackupSizeLimit.parse("1", SizeUnit.GB))
        // Beyond Int range, as a Long.
        assertEquals(SizeLimitInput.Valid(3_221_225_472), BackupSizeLimit.parse("3", SizeUnit.GB))
        assertEquals(SizeLimitInput.Valid(1_610_612_736), BackupSizeLimit.parse("1,5", SizeUnit.GB))
        assertEquals(SizeLimitInput.Valid(524_288), BackupSizeLimit.parse(".5", SizeUnit.MB))
        // 1024 GB is the largest; anything bigger is refused rather than wrapped around.
        assertEquals(SizeLimitInput.Valid(BackupSizeLimit.MAX_BYTES), BackupSizeLimit.parse("1024", SizeUnit.GB))
        assertEquals(SizeLimitProblem.TOO_LARGE, problem("1025", SizeUnit.GB))
        assertEquals(SizeLimitProblem.TOO_LARGE, problem("9223372036854775807", SizeUnit.GB))
        assertEquals(SizeLimitProblem.TOO_LARGE, problem("9".repeat(40)))
        assertFalse(BackupSizeLimit.isAcceptable(-1))
        assertFalse(BackupSizeLimit.isAcceptable(Long.MAX_VALUE))
    }

    @Test fun `presets and the editor agree and near-equal sizes show exact bytes`() {
        assertEquals(
            listOf(26_214_400L, 104_857_600L, 524_288_000L, 1_073_741_824L, 2_147_483_648L),
            BackupSizeLimit.PRESETS,
        )
        BackupSizeLimit.PRESETS.forEach { preset ->
            val (text, unit) = BackupSizeLimit.editableValue(preset, Locale.US)
            assertEquals(SizeLimitInput.Valid(preset), BackupSizeLimit.parse(text, unit))
        }
        assertEquals("100 MB" to "100 MB", BackupSizeLimit.compare(limit, limit, Locale.US))
        val (size, shown) = BackupSizeLimit.compare(limit + 1, limit, Locale.US)
        assertEquals("100 MB (104,857,601 bytes)", size)
        assertEquals("100 MB (104,857,600 bytes)", shown)
    }

    @Test fun `skipping is allowed before encryption but never once uploading has started`() {
        listOf(BackupStatus.DISCOVERED, BackupStatus.QUEUED, BackupStatus.WAITING_FOR_WIFI, BackupStatus.ENCRYPTING,
            BackupStatus.PAUSED, BackupStatus.FAILED_RETRYABLE, BackupStatus.FAILED_PERMANENTLY)
            .forEach { assertTrue(it.name, BackupStateMachine.canTransition(it, BackupStatus.SKIPPED_SIZE_LIMIT)) }
        assertFalse(BackupStateMachine.canTransition(BackupStatus.UPLOADING, BackupStatus.SKIPPED_SIZE_LIMIT))
        assertFalse(BackupStateMachine.canTransition(BackupStatus.VERIFYING, BackupStatus.SKIPPED_SIZE_LIMIT))
        assertTrue(BackupStateMachine.canTransition(BackupStatus.SKIPPED_SIZE_LIMIT, BackupStatus.QUEUED))
        assertTrue(BackupStatus.SKIPPED_SIZE_LIMIT.isSkipped)
        assertFalse("skipped is not a failure", BackupStatus.SKIPPED_SIZE_LIMIT.isFailed)
        assertFalse(BackupStatus.SKIPPED_SIZE_LIMIT.isPending)
    }

    // Recovery categories and the only actions each allows.

    private fun verdict(remote: RemoteAvailability, local: LocalCopy, discovered: Boolean = false) =
        RecoveryClassifier.classifyBackup(remote, local, discovered)!!

    @Test fun `each combination of phone and telegram gets its category and only possible actions`() {
        val deleted = verdict(RemoteAvailability.AVAILABLE, LocalCopy.DELETED)
        assertEquals(RecoveryCategory.DELETED_LOCALLY, deleted.category)
        assertEquals(setOf(RepairAction.RESTORE), RecoveryClassifier.actions(deleted))

        val lostRemote = verdict(RemoteAvailability.MISSING, LocalCopy.PRESENT)
        assertEquals(RecoveryCategory.BACKUP_MISSING, lostRemote.category)
        assertEquals(setOf(RepairAction.BACK_UP_AGAIN), RecoveryClassifier.actions(lostRemote))

        val both = verdict(RemoteAvailability.MISSING, LocalCopy.DELETED)
        assertEquals(RecoveryCategory.UNRECOVERABLE, both.category)
        assertEquals(setOf(RepairAction.REMOVE_ENTRY), RecoveryClassifier.actions(both))

        val protected = verdict(RemoteAvailability.AVAILABLE, LocalCopy.PRESENT)
        assertEquals(RecoveryCategory.PROTECTED, protected.category)
        assertTrue(RecoveryClassifier.actions(protected).isEmpty())

        val found = verdict(RemoteAvailability.AVAILABLE, LocalCopy.NEVER_SEEN, discovered = true)
        assertEquals(RecoveryCategory.DISCOVERED, found.category)
        assertEquals(setOf(RepairAction.RESTORE), RecoveryClassifier.actions(found))

        val notBackedUp = RecoveryVerdict(RecoveryCategory.NOT_BACKED_UP)
        assertEquals(setOf(RepairAction.BACK_UP), RecoveryClassifier.actions(notBackedUp))
        listOf(RecoveryNote.EXCLUDED, RecoveryNote.EXCEEDS_SIZE_LIMIT, RecoveryNote.SIZE_UNKNOWN, RecoveryNote.ALREADY_QUEUED)
            .forEach { note ->
                assertTrue(note.name, RecoveryClassifier.actions(notBackedUp.copy(note = note)).isEmpty())
            }
    }

    @Test fun `deletion is only claimed when it can be seen and unchecked items are never called missing`() {
        val hidden = verdict(RemoteAvailability.AVAILABLE, LocalCopy.NOT_VISIBLE)
        assertEquals(RecoveryCategory.PROTECTED, hidden.category)
        val corrupt = verdict(RemoteAvailability.CORRUPTED, LocalCopy.NOT_VISIBLE)
        // No backing up a file that can't be read.
        assertTrue(RecoveryClassifier.actions(corrupt).isEmpty())
        LocalCopy.entries.forEach {
            assertNull(RecoveryClassifier.classifyBackup(RemoteAvailability.UNKNOWN, it, false))
        }
        // A locally deleted file is never offered for backup, because there's nothing to read.
        LocalCopy.entries.filter { it != LocalCopy.PRESENT }.forEach { local ->
            RemoteAvailability.entries.forEach { remote ->
                val result = RecoveryClassifier.classifyBackup(remote, local, false) ?: return@forEach
                assertFalse(RepairAction.BACK_UP_AGAIN in RecoveryClassifier.actions(result) && local != LocalCopy.PRESENT)
            }
        }
    }

    // Restore gestures.

    @Test fun `a tap opens, a long press selects, and while selecting taps toggle`() {
        assertEquals(ItemAction.OPEN, BrowserSelection.resolve(ItemGesture.TAP, selectionActive = false))
        assertEquals(ItemAction.TOGGLE, BrowserSelection.resolve(ItemGesture.LONG_PRESS, selectionActive = false))
        assertEquals(ItemAction.TOGGLE, BrowserSelection.resolve(ItemGesture.CHECKBOX, selectionActive = true))
        assertEquals(ItemAction.TOGGLE, BrowserSelection.resolve(ItemGesture.TAP, selectionActive = true))
        assertEquals(setOf("a"), BrowserSelection.toggle(emptySet(), "a"))
        assertEquals(emptySet<String>(), BrowserSelection.toggle(setOf("a"), "a"))
    }
}
