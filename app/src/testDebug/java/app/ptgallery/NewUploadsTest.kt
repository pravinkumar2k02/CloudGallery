package app.ptgallery

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.crypto.KeySlots
import app.ptgallery.crypto.RecoverySecret
import app.ptgallery.crypto.SealedHeader
import app.ptgallery.data.db.ObjectState
import app.ptgallery.data.security.SecretStore
import app.ptgallery.data.security.VaultRepository
import app.ptgallery.data.telegram.FakeTelegramGateway
import app.ptgallery.restore.RemoteCatalogService
import app.ptgallery.data.db.TombstoneEntity
import app.ptgallery.sync.NewUploadsFinder
import app.ptgallery.sync.NewUploadsScheduler
import app.ptgallery.sync.UploadsCheck
import app.ptgallery.sync.UploadsSkipped
import app.ptgallery.testing.FakeMediaSource
import app.ptgallery.testing.Harness
import app.ptgallery.testing.PART
import app.ptgallery.testing.SoftwareDeviceCipher
import app.ptgallery.testing.content
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Files that something else put in the backup chat (the Windows program's upload: encrypted parts
 * and no new index) are listed by the phone on its own, without a recovery scan.
 *
 * "Something else" is modelled the way the recovery-scan tests do it: the phone backs files up as
 * usual, then forgets one, so that its parts are in the chat and its index never heard of them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class NewUploadsTest {
    @get:Rule val folder = TemporaryFolder()
    @get:Rule val timeout: Timeout = Timeout(180, TimeUnit.SECONDS)

    private lateinit var app: Harness
    private val others = ArrayList<Harness>()
    private val keys = HashMap<String, String>()
    private val ids = HashMap<String, String>()

    @Before fun backUpFourFiles() = runBlocking {
        app = Harness(ApplicationProvider.getApplicationContext(), folder.root)
        listOf("one", "two", "three").forEachIndexed { i, name -> keys[name] = app.media.add("$name.jpg", content(5_000 + i, 70 + i)) }
        // Three parts.
        keys["big"] = app.media.add("big.mp4", content((2 * PART + 5_000).toInt(), 90))
        app.backUpEverything()
        keys.forEach { (name, key) -> ids[name] = app.objectFor(key)!!.objectId }
    }

    @After fun tearDown() {
        app.close()
        others.forEach { it.close() }
    }

    private fun finder(
        device: Harness = app,
        gapMs: Long = 0,
        uploading: () -> Boolean = { false },
    ) = NewUploadsFinder(
        device.database, device.telegram, device.catalogs, device.restore, device.network, device.settings, device.leases,
        device.thumbnails, { device.now.get() }, uploading = uploading, authTimeoutMs = 2_000, minimumGapMs = gapMs,
    )

    /** The phone's index never heard of this file: to it, it was added by something else. */
    private suspend fun forget(name: String) {
        app.database.backup().deleteObject(ids.getValue(name))
        app.database.localMedia().delete(listOf(keys.getValue(name)))
        app.media.remove(keys.getValue(name))
    }

    /** A new file reaches the chat after the earlier looks: its parts have newer message ids. */
    private suspend fun arrive(name: String) {
        keys[name] = app.media.add("$name.jpg", content(4_000 + name.length, name.hashCode()))
        app.backUpEverything()
        ids[name] = app.objectFor(keys.getValue(name))!!.objectId
        forget(name)
    }

    private suspend fun allObjects() = app.database.backup().allObjects().map { it.objectId }.toSet()

    /** Takes a part out of the chat, returning how to put it back (it arrives late). */
    private fun holdBack(messageId: Long): () -> Unit {
        val file = app.telegram.fileFor(messageId)!!
        val name = file.name
        val bytes = file.readBytes()
        val directory = file.parentFile!!
        check(file.delete())
        return { File(directory, name).writeBytes(bytes) }
    }

    private suspend fun partIds(name: String) = app.database.backup().parts(ids.getValue(name)).map { it.messageId }

    @Test fun `a file added from elsewhere is listed without a recovery scan`() = runBlocking {
        forget("two")
        assertFalse(ids.getValue("two") in allObjects())

        val result = finder().check()

        assertEquals(UploadsCheck.Looked(imported = 1, unfinished = 0), result)
        val added = app.database.backup().getObject(ids.getValue("two"))!!
        assertEquals(ObjectState.COMPLETE, added.state)
        assertEquals(1, app.database.backup().parts(added.objectId).size)
        // The phone puts it into the next index it publishes.
        assertTrue(app.settings.current().catalogDirty)
        // What was already known is not touched.
        assertEquals(ids.values.toSet(), allObjects())
    }

    /**
     * The real thing: parts written by the Windows program's own writer (`windows/ptg-core`), put into
     * the chat by hand. The phone holds the vault they were written for; no secret is given.
     */
    @Test fun `parts written by the Windows program are listed with the phone's own key`() = runBlocking {
        val root = File("../windows/ptg-core/tests/fixtures")
        val dir = File(root, "rust-written")
        assumeTrue("Rust-written fixtures not present in this checkout", File(dir, "manifest.json").isFile)
        val passphrase = Json.parseToJsonElement(File(root, "manifest.json").readText()).jsonObject
            .getValue("vaults").jsonArray.map { it.jsonObject }.first { it.getValue("name").jsonPrimitive.content == "main" }
            .getValue("passphraseCodePoints").jsonArray.let { points -> buildString { points.forEach { appendCodePoint(it.jsonPrimitive.int) } } }
        val objects = Json.parseToJsonElement(File(dir, "manifest.json").readText()).jsonObject.getValue("objects").jsonArray
            .map { it.jsonObject }

        val phone = Harness(ApplicationProvider.getApplicationContext(), folder.root, createVault = false).also { others += it }
        phone.settings.update { it.copy(cloudBackupEnabled = true) }
        // The phone already holds this vault's key, as it does for its own backups.
        val first = File(dir, objects.first().getValue("parts").jsonArray.first().jsonPrimitive.content).readBytes()
        val header = SealedHeader.read(first.copyOf(minOf(first.size, 64 * 1024)).inputStream()).header
        // (The harness's key derivation is a fast stand-in; these slots were made with the real one.)
        val vaults = VaultRepository(
            SecretStore(File(folder.root, "real-secrets"), SoftwareDeviceCipher()), File(folder.root, "real-vault.json"), KeySlots(),
        )
        vaults.unlockAndRemember(header.vaultId, header.keySlots, RecoverySecret.Passphrase(passphrase))
        val catalogs = RemoteCatalogService(
            phone.telegram, vaults, phone.database, phone.settings, File(folder.root, "real-catalog"), Dispatchers.IO, { phone.now.get() },
        )

        val documents = File(folder.root, "telegram/documents").also { it.mkdirs() }
        var messageId = 5_000L
        val dateSeconds = phone.now.get() / 1000
        // As the Windows program sends them: one after another, parts in order, no index.
        for (item in objects) for (name in item.getValue("parts").jsonArray.map { it.jsonPrimitive.content }) {
            File(dir, name).copyTo(File(documents, "${FakeTelegramGateway.USER_ID}~${messageId++}~$dateSeconds~$name"))
        }

        val finder = NewUploadsFinder(
            phone.database, phone.telegram, catalogs, phone.restore, phone.network, phone.settings, phone.leases,
            phone.thumbnails, { phone.now.get() }, authTimeoutMs = 2_000, minimumGapMs = 0,
        )

        assertEquals(UploadsCheck.Looked(imported = objects.size, unfinished = 0), finder.check())

        for (item in objects) {
            val added = phone.database.backup().getObject(item.getValue("objectId").jsonPrimitive.content)!!
            assertEquals(ObjectState.COMPLETE, added.state)
            assertEquals(item.getValue("size").jsonPrimitive.content.toLong(), added.plaintextSize)
            assertEquals(item.getValue("sha256").jsonPrimitive.content, added.plaintextSha256)
            assertEquals(item.getValue("partCount").jsonPrimitive.int, phone.database.backup().parts(added.objectId).size)
        }
        assertTrue(phone.settings.current().catalogDirty)
    }

    @Test fun `a file in several parts is listed once all its parts are there`() = runBlocking {
        forget("big")

        assertEquals(UploadsCheck.Looked(1, 0), finder().check())

        assertEquals(3, app.database.backup().parts(ids.getValue("big")).size)
    }

    @Test fun `a second look reads nothing again and later ones read only what is new`() = runBlocking {
        val lists = java.util.concurrent.atomic.AtomicInteger()
        forget("one")
        val finder = finder()
        assertEquals(UploadsCheck.Looked(1, 0), finder.check())
        val read = app.telegram.prefixDownloads.size

        app.telegram.faults.beforeRequest = { if (it == "list") lists.incrementAndGet() }
        assertEquals(UploadsCheck.Looked(0, 0), finder.check())
        assertEquals("nothing was opened again", read, app.telegram.prefixDownloads.size)
        assertEquals("it stopped at the end of what it had already seen", 1, lists.get())

        arrive("four")
        lists.set(0)

        assertEquals(UploadsCheck.Looked(1, 0), finder.check())
        assertEquals("only the new file was opened", read + 1, app.telegram.prefixDownloads.size)
        assertEquals(1, lists.get())
        app.telegram.faults.beforeRequest = null
    }

    @Test fun `an upload that is still arriving is picked up when its last part lands`() = runBlocking {
        val parts = partIds("big")
        val putBack = holdBack(parts.max())
        forget("big")
        val finder = finder()

        assertEquals(UploadsCheck.Looked(imported = 0, unfinished = 1), finder.check())
        assertNull(app.database.backup().getObject(ids.getValue("big")))

        // Newer files arrive meanwhile. The look must not move past the parts that are still coming.
        keys["late"] = app.media.add("late.jpg", content(3_000, 44))
        app.backUpEverything()
        assertEquals(UploadsCheck.Looked(0, 1), finder.check())
        assertTrue(app.settings.current().uploadsSeenMessageId < parts.min())

        val read = app.telegram.prefixDownloads.size
        assertEquals(UploadsCheck.Looked(0, 1), finder.check())
        assertEquals("an unchanged unfinished file is not opened again", read, app.telegram.prefixDownloads.size)

        putBack()
        assertEquals(UploadsCheck.Looked(imported = 1, unfinished = 0), finder.check())
        assertEquals(3, app.database.backup().parts(ids.getValue("big")).size)
        assertTrue(app.settings.current().uploadsSeenMessageId >= parts.max())
    }

    @Test fun `parts that stopped arriving long ago no longer hold the look back`() = runBlocking {
        val parts = partIds("big")
        holdBack(parts.max())
        forget("big")
        val finder = finder()
        assertEquals(UploadsCheck.Looked(0, 1), finder.check())
        assertTrue(app.settings.current().uploadsSeenMessageId < parts.min())

        app.now.addAndGet(NewUploadsFinder.ABANDONED_AFTER_MS + 60_000)

        assertEquals(UploadsCheck.Looked(0, 1), finder.check())
        assertTrue(app.settings.current().uploadsSeenMessageId >= parts.max())
        assertNull(app.database.backup().getObject(ids.getValue("big")))
    }

    @Test fun `files of another backup and deleted files are left alone`() = runBlocking {
        val stranger = Harness(ApplicationProvider.getApplicationContext(), folder.root, app.telegram, media = FakeMediaSource())
            .also { others += it }
        stranger.media.add("stranger.jpg", content(4_500, 55))
        stranger.backUpEverything()
        // One the phone deleted for good: its parts are still in the chat.
        forget("three")
        app.database.tombstones().upsert(listOf(TombstoneEntity(ids.getValue("three"), app.now.get())))
        val before = allObjects()

        assertEquals(UploadsCheck.Looked(0, 0), finder().check())

        assertEquals(before, allObjects())
        assertTrue(app.settings.current().uploadsSeenMessageId > 0)
    }

    @Test fun `a look does not happen when the switch is off, nothing is set up, or the phone is uploading`() = runBlocking {
        forget("two")

        app.settings.update { it.copy(findNewUploads = false) }
        assertEquals(UploadsCheck.Skipped(UploadsSkipped.OFF), finder().check())
        app.settings.update { it.copy(findNewUploads = true, cloudBackupEnabled = false) }
        assertEquals(UploadsCheck.Skipped(UploadsSkipped.NOT_SET_UP), finder().check())
        app.settings.update { it.copy(cloudBackupEnabled = true) }
        assertEquals(UploadsCheck.Skipped(UploadsSkipped.BUSY), finder(uploading = { true }).check())

        assertFalse(ids.getValue("two") in allObjects())
        assertEquals(UploadsCheck.Looked(1, 0), finder().check())
    }

    @Test fun `looks are spaced out unless the user asks`() = runBlocking {
        val finder = finder(gapMs = NewUploadsFinder.MINIMUM_GAP_MS)
        assertEquals(UploadsCheck.Looked(0, 0), finder.check())
        assertEquals(UploadsCheck.Skipped(UploadsSkipped.TOO_SOON), finder.check())
        arrive("two-new")
        assertEquals(UploadsCheck.Looked(1, 0), finder.check(force = true))
        arrive("three-new")
        app.now.addAndGet(NewUploadsFinder.MINIMUM_GAP_MS + 1_000)
        assertEquals(UploadsCheck.Looked(1, 0), finder.check())
    }

    @Test fun `a file sent from the PC is listed within the time the open app waits between looks`() = runBlocking {
        val finder = finder(gapMs = NewUploadsFinder.MINIMUM_GAP_MS)
        assertEquals(UploadsCheck.Looked(0, 0), finder.check())
        arrive("two-new")
        // The open app asks again after WHILE_OPEN_MS; the finder's own gap must not swallow that look.
        app.now.addAndGet(NewUploadsScheduler.WHILE_OPEN_MS)
        assertEquals(UploadsCheck.Looked(1, 0), finder.check())
        assertTrue("a PC upload should show within half a minute", NewUploadsScheduler.WHILE_OPEN_MS <= 30_000)
        assertTrue(NewUploadsScheduler.WHILE_OPEN_MS >= NewUploadsFinder.MINIMUM_GAP_MS)
    }

    @Test fun `a refusal from Telegram stops the look, and the next one waits and then carries on`() = runBlocking {
        forget("two")
        val finder = finder()
        app.telegram.faults.beforeRequest = { if (it == "list") throw AppException(AppError.FloodWait(30)) }

        assertEquals(UploadsCheck.Failed(AppError.FloodWait(30)), finder.check())
        assertEquals(app.now.get() + 31_000, app.settings.current().floodWaitUntilMs)
        assertEquals(0L, app.settings.current().uploadsSeenMessageId)

        app.telegram.faults.beforeRequest = null
        assertEquals(UploadsCheck.Skipped(UploadsSkipped.FLOOD_WAIT), finder.check())
        app.now.addAndGet(32_000)
        assertEquals(UploadsCheck.Looked(1, 0), finder.check())
        assertNotNull(app.database.backup().getObject(ids.getValue("two")))
    }

    @Test fun `losing the connection part way changes nothing and the next look does the work`() = runBlocking {
        forget("two")
        forget("one")
        val finder = finder()
        var prefixes = 0
        // The first file opens; the connection drops before the second.
        app.telegram.faults.beforeRequest = {
            if (it == "prefix" && ++prefixes == 2) throw AppException(AppError.NoInternet)
        }

        val first = finder.check()

        assertEquals(UploadsCheck.Failed(AppError.NoInternet), first)
        assertEquals("the look will start from the same place", 0L, app.settings.current().uploadsSeenMessageId)
        app.telegram.faults.beforeRequest = null
        // One of the two is in already; the other is added now, and nothing is doubled.
        assertEquals(UploadsCheck.Looked(1, 0), finder.check())
        assertTrue(ids.getValue("one") in allObjects() && ids.getValue("two") in allObjects())
    }
}
