package app.ptgallery.common

import app.ptgallery.common.backup.BackupMode
import app.ptgallery.common.backup.BackupStateMachine
import app.ptgallery.common.backup.ChangeStamp
import app.ptgallery.common.backup.ConditionEvaluator
import app.ptgallery.common.backup.ConditionSettings
import app.ptgallery.common.backup.ContentFingerprint
import app.ptgallery.common.backup.DeviceConditions
import app.ptgallery.common.backup.DuplicateDecision
import app.ptgallery.common.backup.DuplicateDetector
import app.ptgallery.common.backup.KnownObject
import app.ptgallery.common.backup.NetworkDecision
import app.ptgallery.common.backup.NetworkPolicyEvaluator
import app.ptgallery.common.backup.NetworkPolicySettings
import app.ptgallery.common.backup.NetworkSnapshot
import app.ptgallery.common.backup.PartPlanner
import app.ptgallery.common.backup.RetryDecision
import app.ptgallery.common.backup.RetryPolicy
import app.ptgallery.common.backup.Transport
import app.ptgallery.common.backup.UploadContext
import app.ptgallery.common.error.AppError
import app.ptgallery.common.io.Hashing
import app.ptgallery.common.model.BackupStatus
import app.ptgallery.common.model.WaitReason
import app.ptgallery.common.telegram.RemoteNaming
import app.ptgallery.common.telegram.TelegramCredentials
import app.ptgallery.common.telegram.TelegramErrorParser
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private val wifi = NetworkSnapshot(Transport.WIFI, validated = true, metered = false, roaming = false, dataSaverRestricted = false)
private val meteredWifi = wifi.copy(metered = true)
private val mobile = wifi.copy(transport = Transport.CELLULAR, metered = true)
private val auto = UploadContext(userInitiated = false, itemBytes = 1_000, mobileBytesUsedToday = 0)
private val manual = auto.copy(userInitiated = true)

class NetworkPolicyTest {
    private fun reason(n: NetworkSnapshot, s: NetworkPolicySettings, c: UploadContext = auto): WaitReason? =
        (NetworkPolicyEvaluator.evaluate(n, s, c) as? NetworkDecision.Blocked)?.reason

    @Test fun `default policy is wifi only without roaming or metered wifi`() {
        val defaults = NetworkPolicySettings()
        assertEquals(BackupMode.WIFI_ONLY, defaults.mode)
        assertFalse(defaults.allowRoaming)
        assertFalse(defaults.allowMeteredWifi)
    }

    @Test fun `wifi only never allows mobile data even for user initiated backups`() {
        val s = NetworkPolicySettings(mode = BackupMode.WIFI_ONLY, manualMayUseMobile = true, allowRoaming = true)
        for (context in listOf(auto, manual)) {
            assertEquals(WaitReason.WIFI_REQUIRED, reason(mobile, s, context))
            // Unmetered cellular and unidentified transports (for example an opaque VPN) fail closed.
            assertEquals(WaitReason.WIFI_REQUIRED, reason(mobile.copy(metered = false), s, context))
            assertEquals(WaitReason.WIFI_REQUIRED, reason(wifi.copy(transport = Transport.OTHER), s, context))
        }
        assertEquals(NetworkDecision.Allowed(false), NetworkPolicyEvaluator.evaluate(wifi, s, auto))
        assertEquals(NetworkDecision.Allowed(false), NetworkPolicyEvaluator.evaluate(wifi.copy(transport = Transport.ETHERNET), s, auto))
    }

    @Test fun `wifi or mobile works over either network`() {
        val s = NetworkPolicySettings(mode = BackupMode.WIFI_OR_MOBILE)
        assertEquals(NetworkDecision.Allowed(false), NetworkPolicyEvaluator.evaluate(wifi, s, auto))
        assertEquals(NetworkDecision.Allowed(true), NetworkPolicyEvaluator.evaluate(mobile, s, auto))
    }

    @Test fun `metered wifi needs explicit permission`() {
        assertEquals(WaitReason.METERED_WIFI_NOT_ALLOWED, reason(meteredWifi, NetworkPolicySettings()))
        assertNull(reason(meteredWifi, NetworkPolicySettings(allowMeteredWifi = true)))
    }

    @Test fun `roaming is blocked unless enabled`() {
        val s = NetworkPolicySettings(mode = BackupMode.WIFI_OR_MOBILE)
        assertEquals(WaitReason.ROAMING_NOT_ALLOWED, reason(mobile.copy(roaming = true), s))
        assertNull(reason(mobile.copy(roaming = true), s.copy(allowRoaming = true)))
    }

    @Test fun `offline captive portal and data saver block`() {
        val s = NetworkPolicySettings(mode = BackupMode.WIFI_OR_MOBILE, allowMeteredWifi = true)
        assertEquals(WaitReason.NO_NETWORK, reason(NetworkSnapshot.OFFLINE, s))
        assertEquals(WaitReason.NO_INTERNET, reason(wifi.copy(validated = false), s))
        assertEquals(WaitReason.DATA_SAVER, reason(mobile.copy(dataSaverRestricted = true), s))
        assertNull(reason(wifi.copy(dataSaverRestricted = true), s))
    }

    @Test fun `manual mode blocks automatic uploads and keeps mobile off by default`() {
        val s = NetworkPolicySettings(mode = BackupMode.MANUAL_ONLY)
        assertEquals(WaitReason.MANUAL_MODE, reason(wifi, s, auto))
        assertNull(reason(wifi, s, manual))
        assertEquals(WaitReason.WIFI_REQUIRED, reason(mobile, s, manual))
        assertNull(reason(mobile, s.copy(manualMayUseMobile = true), manual))
    }

    @Test fun `mobile limits and pause apply only to mobile`() {
        val s = NetworkPolicySettings(
            mode = BackupMode.WIFI_OR_MOBILE, mobileItemLimitBytes = 500, mobileDailyLimitBytes = 10_000,
        )
        assertEquals(WaitReason.MOBILE_FILE_TOO_LARGE, reason(mobile, s))
        assertNull(reason(wifi, s))
        val small = auto.copy(itemBytes = 400, bytesToSend = 400)
        assertNull(reason(mobile, s, small.copy(mobileBytesUsedToday = 9_600)))
        assertEquals(WaitReason.MOBILE_DAILY_LIMIT, reason(mobile, s, small.copy(mobileBytesUsedToday = 9_601)))
        assertEquals(WaitReason.MOBILE_PAUSED, reason(mobile, s.copy(pauseOnMobile = true), small))
    }

    @Test fun `device conditions are evaluated in order of severity`() {
        val healthy = DeviceConditions(charging = false, batteryPercent = 80, powerSaveMode = false, thermallyThrottled = false)
        val s = ConditionSettings()
        assertNull(ConditionEvaluator.blockingReason(healthy, s))
        assertEquals(WaitReason.DEVICE_HOT, ConditionEvaluator.blockingReason(healthy.copy(thermallyThrottled = true), s))
        assertEquals(WaitReason.BATTERY_LOW, ConditionEvaluator.blockingReason(healthy.copy(batteryPercent = 10), s))
        assertNull(ConditionEvaluator.blockingReason(healthy.copy(batteryPercent = 10, charging = true), s))
        assertEquals(WaitReason.BATTERY_SAVER, ConditionEvaluator.blockingReason(healthy.copy(powerSaveMode = true), s))
        assertEquals(WaitReason.NOT_CHARGING, ConditionEvaluator.blockingReason(healthy, s.copy(onlyWhileCharging = true)))
    }
}

class RetryPolicyTest {
    private val policy = RetryPolicy(baseDelayMs = 1_000, maxDelayMs = 60_000, maxAttempts = 5, random = Random(1))

    @Test fun `backoff grows exponentially with jitter inside the window`() {
        for (attempt in 1..12) {
            val ceiling = minOf(60_000L, 1_000L shl (attempt - 1))
            repeat(50) {
                val delay = policy.backoffDelayMs(attempt)
                assertTrue("attempt $attempt delay $delay", delay in ceiling / 2..ceiling)
            }
        }
        assertTrue((1..40).map { policy.backoffDelayMs(6) }.toSet().size > 1)
    }

    @Test fun `flood wait is honoured exactly and globally even after many attempts`() {
        val decision = policy.decide(AppError.FloodWait(300), attempt = 50)
        assertEquals(RetryDecision.GlobalFloodWait(301_000), decision)
    }

    @Test fun `transient errors retry then give up and permanent errors give up at once`() {
        assertTrue(policy.decide(AppError.NoInternet, 4) is RetryDecision.RetryAfter)
        assertEquals(RetryDecision.GiveUp, policy.decide(AppError.NoInternet, 5))
        assertEquals(RetryDecision.GiveUp, policy.decide(AppError.MediaRemoved, 1))
        assertEquals(RetryDecision.RequireSignIn, policy.decide(AppError.TelegramAuthExpired, 1))
    }

    @Test fun `telegram error strings map to typed errors`() {
        fun parse(code: Int, text: String) = TelegramErrorParser.parse(code, text)
        assertEquals(AppError.FloodWait(37), parse(429, "Too Many Requests: retry after 37"))
        assertEquals(AppError.FloodWait(120), parse(420, "FLOOD_WAIT_120"))
        assertEquals(AppError.InvalidCode, parse(400, "PHONE_CODE_INVALID"))
        assertEquals(AppError.CodeExpired, parse(400, "PHONE_CODE_EXPIRED"))
        assertEquals(AppError.InvalidPassword, parse(400, "PASSWORD_HASH_INVALID"))
        assertEquals(AppError.InvalidPhoneNumber, parse(400, "PHONE_NUMBER_INVALID"))
        assertEquals(AppError.InvalidApiCredentials, parse(400, "API_ID_INVALID"))
        assertEquals(AppError.ClientTooOld, parse(406, "UPDATE_APP_TO_LOGIN"))
        assertEquals(AppError.TelegramAuthExpired, parse(401, "Unauthorized"))
        assertEquals(AppError.Telegram(500, "UNSPECIFIED"), parse(500, "something about +4915112345678"))
    }
}

class StateMachineTest {
    @Test fun `backed up is only reachable through verification or de-duplication`() {
        val into = BackupStatus.entries.filter { it != BackupStatus.BACKED_UP && BackupStateMachine.canTransition(it, BackupStatus.BACKED_UP) }
        assertFalse(BackupStatus.UPLOADING in into)
        assertFalse(BackupStatus.FAILED_RETRYABLE in into)
        assertFalse(BackupStatus.FAILED_PERMANENTLY in into)
        assertFalse(BackupStatus.PAUSED in into)
        assertTrue(BackupStatus.VERIFYING in into)
    }

    @Test fun `normal upload and restore paths are legal`() {
        val path = listOf(
            BackupStatus.DISCOVERED, BackupStatus.QUEUED, BackupStatus.WAITING_FOR_WIFI, BackupStatus.ENCRYPTING,
            BackupStatus.UPLOADING, BackupStatus.ENCRYPTING, BackupStatus.UPLOADING, BackupStatus.VERIFYING,
            BackupStatus.BACKED_UP, BackupStatus.RESTORING, BackupStatus.RESTORED, BackupStatus.REMOTE_DELETED,
            BackupStatus.QUEUED, BackupStatus.PAUSED, BackupStatus.QUEUED,
        )
        path.zipWithNext().forEach { (from, to) -> assertTrue("$from -> $to", BackupStateMachine.canTransition(from, to)) }
    }

    @Test(expected = IllegalStateException::class)
    fun `illegal transitions throw`() {
        BackupStateMachine.requireTransition(BackupStatus.DISCOVERED, BackupStatus.UPLOADING)
    }

    @Test fun `process death returns in-flight work to the queue only`() {
        BackupStatus.entries.forEach {
            val recovered = BackupStateMachine.recoverAfterProcessDeath(it)
            assertEquals(if (it.isActive) BackupStatus.QUEUED else it, recovered)
            assertTrue(BackupStateMachine.canTransition(it, recovered))
        }
    }

    @Test fun `every wait reason maps to a state reachable from the queue`() {
        WaitReason.entries.forEach {
            assertTrue(it.name, BackupStateMachine.canTransition(BackupStatus.QUEUED, it.status()))
        }
    }
}

class DedupeAndPlanningTest {
    private val print = ContentFingerprint(10, "aa")

    @Test fun `unchanged content is never uploaded again`() {
        val own = KnownObject("x", print, 2)
        assertEquals(DuplicateDecision.Unchanged, DuplicateDetector.decide(print, own, own))
    }

    @Test fun `identical content elsewhere is linked and modified content gets a new version`() {
        assertEquals(DuplicateDecision.LinkExisting("y"), DuplicateDetector.decide(print, null, KnownObject("y", print, 1)))
        val old = KnownObject("x", ContentFingerprint(10, "bb"), 2)
        assertEquals(DuplicateDecision.UploadNew(3, "x"), DuplicateDetector.decide(print, old, null))
        assertEquals(DuplicateDecision.UploadNew(1, null), DuplicateDetector.decide(print, null, null))
    }

    @Test fun `change stamp triggers hashing only when something moved`() {
        val stamp = ChangeStamp(10, 20, 3)
        assertTrue(DuplicateDetector.needsFingerprint(null, stamp))
        assertFalse(DuplicateDetector.needsFingerprint(stamp.encode(), stamp))
        assertTrue(DuplicateDetector.needsFingerprint(stamp.encode(), stamp.copy(generation = 4)))
    }

    @Test fun `parts respect the limit reported at run time`() {
        val chunk = 1 shl 20
        val limit = 20L * chunk
        val part = PartPlanner.partPlaintextSize(chunk, limit)
        assertEquals(0L, part % chunk)
        assertTrue(part + (part / chunk) * PartPlanner.CHUNK_OVERHEAD_BYTES + PartPlanner.CONTAINER_RESERVE_BYTES <= limit)
        assertEquals(PartPlanner.PREFERRED_PART_BYTES, PartPlanner.partPlaintextSize(chunk, 4L shl 30))
        assertEquals(3, PartPlanner.partCount(2 * part + 1, part))
        assertEquals(1L, PartPlanner.partLength(2 * part + 1, part, 2))
        assertEquals(1, PartPlanner.partCount(0, part))
    }

    @Test fun `segment hashes cover the stream exactly`() {
        val data = Random(3).nextBytes(1_000_000)
        val result = Hashing.fingerprint(data.inputStream(), 300_000)
        assertEquals(data.size.toLong(), result.sizeBytes)
        assertEquals(Hashing.sha256Hex(data), result.sha256)
        assertEquals(4, result.segmentSha256.size)
        assertEquals(Hashing.sha256Hex(data.copyOfRange(900_000, 1_000_000)), result.segmentSha256.last())
        assertEquals(1, Hashing.fingerprint(ByteArray(0).inputStream(), 10).segmentSha256.size)
        assertEquals(2, Hashing.fingerprint(ByteArray(20).inputStream(), 10).segmentSha256.size)
    }

    @Test fun `remote names and captions carry only random identifiers`() {
        val id = "0123456789abcdef0123456789abcdef"
        val name = RemoteNaming.mediaFileName(id, 4, "00ff00ff00ff00ff")
        assertEquals(RemoteNaming.Parsed.MediaPart(id, 4), RemoteNaming.parse(name))
        assertEquals(RemoteNaming.Parsed.Catalog(id, 12), RemoteNaming.parse(RemoteNaming.catalogFileName(id, 12, "00ff00ff00ff00ff")))
        assertNull(RemoteNaming.parse("IMG_2024.jpg"))
        assertEquals("PTG1 M", RemoteNaming.MEDIA_CAPTION)
        assertEquals("PTG1 C", RemoteNaming.CATALOG_CAPTION)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a human readable name can never be used remotely`() {
        RemoteNaming.mediaFileName("holiday-in-rome", 0, "00ff00ff00ff00ff")
    }

    @Test fun `credentials never print their hash`() {
        val credentials = TelegramCredentials(12345, "0123456789abcdef0123456789abcdef")
        assertTrue(credentials.isWellFormed)
        assertFalse(credentials.toString().contains("0123456789abcdef"))
        assertFalse(TelegramCredentials(0, "x").isWellFormed)
    }
}
