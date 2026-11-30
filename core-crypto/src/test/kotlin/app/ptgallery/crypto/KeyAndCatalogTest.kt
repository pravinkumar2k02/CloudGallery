package app.ptgallery.crypto

import app.ptgallery.common.error.AppError
import app.ptgallery.common.io.hexToBytes
import app.ptgallery.common.model.MediaKind
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class KeyDerivationTest {
    private val floor = Argon2Settings(KdfLimits.MIN_MEMORY_KIB, KdfLimits.MIN_ITERATIONS)

    @Test fun `hkdf matches RFC 5869 test case 1`() {
        val output = Hkdf.derive(
            ByteArray(22) { 0x0b }, "f0f1f2f3f4f5f6f7f8f9".hexToBytes(), "000102030405060708090a0b0c".hexToBytes(), 42,
        )
        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            output.hex(),
        )
    }

    @Test fun `argon2id matches the reference implementation vector`() {
        val output = Argon2id.derive("password".toByteArray(), "somesalt".toByteArray(), Argon2Settings(65536, 2, 1))
        assertEquals("09316115d5cf24ed5a15a31a3ba326e5cf32edc24702987c02b6566f61913cf7", output.hex())
    }

    @Test fun `derivation is deterministic and salt dependent`() {
        val a = Argon2id.derive("correct horse".toByteArray(), ByteArray(16) { 1 }, floor)
        assertArrayEquals(a, Argon2id.derive("correct horse".toByteArray(), ByteArray(16) { 1 }, floor))
        assertFalse(a.contentEquals(Argon2id.derive("correct horse".toByteArray(), ByteArray(16) { 2 }, floor)))
    }

    @Test fun `passphrase and recovery key slots unlock the same vault`() {
        val vault = VaultKey.generate()
        val slots = KeySlots()
        val recovery = RecoveryKey.generate()
        val both = listOf(slots.passphraseSlot(vault, "Tr0ub4dour & three more words", floor), slots.recoveryKeySlot(vault, recovery))

        val byPassphrase = slots.unlock(vault.id, both, RecoverySecret.Passphrase("Tr0ub4dour & three more words"))
        assertArrayEquals(vault.exportMasterKey(), byPassphrase.exportMasterKey())
        val byKey = slots.unlock(vault.id, both, RecoverySecret.Key(recovery))
        assertArrayEquals(vault.exportMasterKey(), byKey.exportMasterKey())

        assertAppError(AppError.WrongRecoverySecret) {
            slots.unlock(vault.id, both, RecoverySecret.Passphrase("tr0ub4dour & three more words"))
        }
        assertAppError(AppError.WrongRecoverySecret) {
            slots.unlock(vault.id, both, RecoverySecret.Key(RecoveryKey.generate()))
        }
        // A slot is bound to its vault id.
        assertAppError(AppError.WrongRecoverySecret) {
            slots.unlock(ByteArray(16), both, RecoverySecret.Key(recovery))
        }
    }

    @Test fun `unicode passphrases are normalised`() {
        val vault = VaultKey.generate()
        val slot = KeySlots().passphraseSlot(vault, "café au lait every morning", floor)
        val opened = KeySlots().unlock(vault.id, listOf(slot), RecoverySecret.Passphrase("café au lait every morning"))
        assertArrayEquals(vault.exportMasterKey(), opened.exportMasterKey())
    }

    @Test fun `weak or absurd parameters in a stored slot are refused before deriving`() {
        var derivations = 0
        val counting = KeySlots(PasswordKdf { _, _, _ -> derivations++; ByteArray(32) })
        for (settings in listOf(Argon2Settings(8, 1), Argon2Settings(Int.MAX_VALUE, 3), Argon2Settings(65536, 10_000))) {
            val hostile = KeySlot(SlotType.PASSPHRASE, settings, ByteArray(16), ByteArray(12), ByteArray(48))
            assertAppError(AppError.CorruptedData) {
                counting.unlock(ByteArray(16), listOf(hostile), RecoverySecret.Passphrase("x"))
            }
        }
        assertEquals(0, derivations)
    }

    @Test fun `key slots survive a container header round trip`() {
        val vault = VaultKey.generate()
        val recovery = RecoveryKey.generate()
        val encoded = encodeObject(payload(10), vault, slots = listOf(KeySlots().recoveryKeySlot(vault, recovery)))
        val header = SealedHeader.read(encoded.parts[0].inputStream()).header
        val reopened = KeySlots().unlock(header.vaultId, header.keySlots, RecoverySecret.Key(recovery))
        assertArrayEquals(payload(10), decryptPart(encoded.parts[0], reopened))
    }

    @Test fun `calibration scales iterations on fast devices`() {
        val result = KdfCalibrator.calibrate(512L * 1024 * 1024) { it.iterations * 50L }
        assertEquals(46 * 1024, result.settings.memoryKiB)
        assertEquals(8, result.settings.iterations)
        assertTrue(result.measuredMs in KdfCalibrator.MIN_TARGET_MS..KdfCalibrator.MAX_TARGET_MS)
    }

    @Test fun `calibration lowers memory on slow devices but never below the floor`() {
        val slow = KdfCalibrator.calibrate(512L * 1024 * 1024) { 5_000L }
        assertEquals(floor, slow.settings)
        val lowHeap = KdfCalibrator.calibrate(40L * 1024 * 1024) { it.iterations * 200L }
        assertEquals(KdfLimits.MIN_MEMORY_KIB, lowHeap.settings.memoryKiB)
        assertTrue(KdfLimits.isAcceptable(lowHeap.settings))
    }

    @Test fun `calibration output is always within limits`() {
        for (cost in listOf(1L, 7L, 60L, 260L, 400L, 900L)) {
            val result = KdfCalibrator.calibrate(1L shl 30) { it.iterations * cost }
            assertTrue("cost $cost", KdfLimits.isAcceptable(result.settings))
        }
    }

    @Test fun `recovery key round trips and tolerates formatting`() {
        repeat(200) {
            val key = RecoveryKey.generate()
            val text = RecoveryKey.format(key)
            assertEquals(9, text.split("-").size)
            assertArrayEquals(key, RecoveryKey.parse(text))
            assertArrayEquals(key, RecoveryKey.parse(text.lowercase().replace("-", " ").replace('0', 'o').replace('1', 'l')))
        }
    }

    @Test fun `recovery key checksum catches single character typos`() {
        val text = RecoveryKey.format(ByteArray(20) { it.toByte() }).replace("-", "")
        var accepted = 0
        var total = 0
        for (i in text.indices) {
            for (c in "0123456789ABCDEFGHJKMNPQRSTVWXYZ") {
                if (c == text[i]) continue
                total++
                if (RecoveryKey.parse(text.substring(0, i) + c + text.substring(i + 1)) != null) accepted++
            }
        }
        assertTrue("$accepted of $total typos accepted", accepted <= 1)
        assertNull(RecoveryKey.parse("too short"))
    }
}

class CatalogTest {
    @get:Rule val folder = TemporaryFolder()

    private fun entry(id: String, name: String = "IMG_1.jpg", parts: Int = 1) = CatalogObject(
        objectId = id, version = 1, kind = MediaKind.PHOTO, plaintextSize = 10, plaintextSha256 = "a".repeat(64),
        chunkSize = CHUNK, partPlaintextSize = CHUNK.toLong(), partCount = parts,
        metadata = MediaMetadata(name, "image/jpeg", albumName = "Family"), createdAtMs = 1,
        parts = List(parts) { CatalogPart(it, 5, 100L + it, "r$it", "u$it", "f$it", 200, "b".repeat(64)) },
    )

    private fun catalog(vault: VaultKey, objects: List<CatalogObject>) = Catalog(
        vaultId = vault.id.hex(), sequence = 3, createdAtMs = 10, objects = objects,
        people = listOf(CatalogPerson("Grandma", objects.map { it.objectId })),
    )

    private fun sealed(catalog: Catalog, vault: VaultKey) = ByteArrayOutputStream().also {
        CatalogCodec.seal(catalog, vault, emptyList(), it)
    }.toByteArray()

    @Test fun `catalog round trips and hides names`() {
        val vault = VaultKey.generate()
        val original = catalog(vault, listOf(entry("1".repeat(32)), entry("2".repeat(32), parts = 3)))
        val bytes = sealed(original, vault)
        val text = bytes.toString(Charsets.ISO_8859_1)
        assertFalse(text.contains("Grandma") || text.contains("Family") || text.contains("IMG_1"))
        val file = folder.newFile().apply { writeBytes(bytes) }
        assertEquals(original, CatalogCodec.open(file, vault).catalog)
    }

    @Test fun `modified catalog is rejected`() {
        val vault = VaultKey.generate()
        val bytes = sealed(catalog(vault, listOf(entry("1".repeat(32)))), vault)
        for (position in listOf(9, 40, 90, bytes.size / 2, bytes.size - 50, bytes.size - 1)) {
            val file = folder.newFile()
            file.writeBytes(bytes.copyOf().also { it[position] = (it[position] + 1).toByte() })
            assertAppError(AppError.CatalogCorrupted, AppError.CorruptedData, AppError.WrongRecoverySecret) {
                CatalogCodec.open(file, vault)
            }
        }
        val truncated = folder.newFile().apply { writeBytes(bytes.copyOf(bytes.size - 10)) }
        assertAppError(AppError.CatalogCorrupted) { CatalogCodec.open(truncated, vault) }
    }

    @Test fun `manifest with a missing or duplicated part is rejected`() {
        val vault = VaultKey.generate()
        val full = entry("1".repeat(32), parts = 3)
        val broken = listOf(
            full.copy(parts = full.parts.dropLast(1)),
            full.copy(parts = listOf(full.parts[0], full.parts[0], full.parts[2])),
        )
        for (bad in broken) {
            val file = folder.newFile().apply { writeBytes(sealed(catalog(vault, listOf(bad)), vault)) }
            assertAppError(AppError.CatalogCorrupted) { CatalogCodec.open(file, vault) }
        }
    }

    @Test fun `a media container cannot be passed off as a catalog`() {
        val encoded = encodeObject(payload(20))
        val file = folder.newFile().apply { writeBytes(encoded.parts[0]) }
        assertAppError(AppError.CatalogCorrupted) { CatalogCodec.open(file, encoded.vault) }
    }

    @Test fun `part metadata rebuilds an object without a catalog`() {
        val original = entry("c".repeat(32), name = "IMG_ü.heic")
        val rebuilt = CatalogObject.decodeFromPart(original.encodeForPart())
        assertEquals(original.copy(parts = emptyList()), rebuilt)
        assertAppError(AppError.CatalogCorrupted) { CatalogObject.decodeFromPart("nope".toByteArray()) }
    }

    @Test fun `merge keeps both sides applies tombstones and prefers local metadata`() {
        val vault = VaultKey.generate()
        val remote = catalog(vault, listOf(entry("1".repeat(32), "old"), entry("2".repeat(32)), entry("3".repeat(32))))
        val local = listOf(entry("1".repeat(32), "new"), entry("4".repeat(32)))
        val (objects, tombstones) = CatalogMerger.merge(local, listOf(Tombstone("2".repeat(32), 5)), remote)
        assertEquals(listOf('1', '3', '4'), objects.map { it.objectId[0] }.sorted())
        assertEquals("new", objects.first { it.objectId[0] == '1' }.metadata.displayName)
        assertEquals(1, tombstones.size)
        assertNotEquals(remote.objects.size, 0)
    }
}
