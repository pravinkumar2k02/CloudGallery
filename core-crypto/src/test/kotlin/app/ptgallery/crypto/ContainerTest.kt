package app.ptgallery.crypto

import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.common.io.Hashing
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ContainerTest {
    @get:Rule val folder = TemporaryFolder()

    private fun files(encoded: EncodedObject, parts: List<ByteArray> = encoded.parts): List<File> =
        parts.map { bytes -> folder.newFile().apply { writeBytes(bytes) } }

    private fun restore(encoded: EncodedObject, parts: List<File>, checkpoint: () -> Unit = {}): File {
        val directory = folder.newFolder()
        val target = File(directory, "restored.bin")
        ObjectDecryptor.decryptToFile(
            parts, encoded.vault, encoded.objectId, encoded.plaintext.size.toLong(), encoded.sha256, target, checkpoint,
        )
        return target
    }

    /** Asserts failure and that the output directory holds no plaintext, partial or final. */
    private fun assertRestoreFailsCleanly(encoded: EncodedObject, parts: List<File>, vararg errors: AppError) {
        val directory = folder.newFolder()
        assertAppError(*errors) {
            ObjectDecryptor.decryptToFile(
                parts, encoded.vault, encoded.objectId, encoded.plaintext.size.toLong(), encoded.sha256,
                File(directory, "restored.bin"),
            )
        }
        assertEquals(emptyList<String>(), directory.list()!!.toList())
    }

    @Test fun `round trip across chunk and part boundaries`() {
        for (size in listOf(0, 1, CHUNK - 1, CHUNK, CHUNK + 1, 2 * CHUNK, 5 * CHUNK + 123, 9 * CHUNK)) {
            val encoded = encodeObject(payload(size, size))
            val restored = restore(encoded, files(encoded))
            assertArrayEquals("size $size", encoded.plaintext, restored.readBytes())
        }
    }

    @Test fun `large input is processed without ever buffering more than one chunk`() {
        // 64 MiB produced on the fly: the writer may only ask for at most one chunk per read.
        val chunk = PtgFormat.DEFAULT_CHUNK_BYTES
        val size = 64L * chunk + 17
        var largestRead = 0
        val source = object : InputStream() {
            var remaining = size
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (remaining == 0L) return -1
                largestRead = maxOf(largestRead, len)
                val count = minOf(len.toLong(), remaining).toInt()
                b.fill(0x5A, off, off + count)
                remaining -= count
                return count
            }
        }
        var written = 0L
        val sink = object : java.io.OutputStream() {
            override fun write(b: Int) { written++ }
            override fun write(b: ByteArray, off: Int, len: Int) { written += len }
        }
        val spec = PartSpec(
            ContainerType.MEDIA_PART, ContainerCategory.VIDEO, ByteArray(16) { 1 }, 0, size, 128L * chunk, chunk,
        )
        val result = ContainerWriter().write(spec, VaultKey.generate(), emptyList(), ByteArray(10), source, sink)
        assertEquals(written, result.ciphertextSize)
        assertTrue(largestRead <= chunk)
        assertTrue(result.ciphertextSize > size)
    }

    @Test fun `every single modified byte is rejected`() {
        val encoded = encodeObject(payload(CHUNK + 200), chunksPerPart = 2)
        val original = encoded.parts.single()
        for (position in original.indices) {
            val tampered = original.copyOf()
            tampered[position] = (tampered[position].toInt() xor 0x01).toByte()
            val outcome = runCatching { decryptPart(tampered, encoded.vault) }
            assertTrue("byte $position accepted", outcome.exceptionOrNull() is AppException)
        }
    }

    @Test fun `authentication tag failure is reported as corrupted data`() {
        val encoded = encodeObject(payload(300))
        val tampered = encoded.parts.single().copyOf()
        val lastTagByte = chunkRecords(tampered).last().last
        tampered[lastTagByte] = (tampered[lastTagByte] + 1).toByte()
        assertAppError(AppError.CorruptedData) { decryptPart(tampered, encoded.vault) }
    }

    @Test fun `wrong key is rejected`() {
        val encoded = encodeObject(payload(500))
        val sameIdOtherKey = VaultKey(encoded.vault.id, SecureRandomSource.nextBytes(32))
        assertAppError(AppError.CorruptedData) { decryptPart(encoded.parts[0], sameIdOtherKey) }
        assertAppError(AppError.WrongRecoverySecret) { decryptPart(encoded.parts[0], VaultKey.generate()) }
    }

    @Test fun `reordered chunks are rejected`() {
        val encoded = encodeObject(payload(2 * CHUNK), chunksPerPart = 2)
        val bytes = encoded.parts.single()
        val (a, b) = chunkRecords(bytes)
        val swapped = bytes.copyOfRange(0, a.first) + bytes.copyOfRange(b.first, b.last + 1) +
            bytes.copyOfRange(a.first, a.last + 1) + bytes.copyOfRange(b.last + 1, bytes.size)
        assertEquals(bytes.size, swapped.size)
        assertAppError(AppError.CorruptedData) { decryptPart(swapped, encoded.vault) }
    }

    @Test fun `reordered chunks with rewritten indices are still rejected`() {
        val encoded = encodeObject(payload(2 * CHUNK), chunksPerPart = 2)
        val bytes = encoded.parts.single()
        val (a, b) = chunkRecords(bytes)
        val first = bytes.copyOfRange(a.first, a.last + 1)
        val second = bytes.copyOfRange(b.first, b.last + 1)
        // Swap payloads but keep the index fields in the "right" order.
        val forged = bytes.copyOfRange(0, a.first) + first.copyOfRange(0, 4) + second.copyOfRange(4, second.size) +
            second.copyOfRange(0, 4) + first.copyOfRange(4, first.size) + bytes.copyOfRange(b.last + 1, bytes.size)
        assertAppError(AppError.CorruptedData) { decryptPart(forged, encoded.vault) }
    }

    @Test fun `a removed or duplicated chunk is rejected`() {
        val encoded = encodeObject(payload(2 * CHUNK), chunksPerPart = 2)
        val bytes = encoded.parts.single()
        val (a, b) = chunkRecords(bytes)
        val removed = bytes.copyOfRange(0, b.first) + bytes.copyOfRange(b.last + 1, bytes.size)
        assertAppError(AppError.CorruptedData, AppError.MissingChunk) { decryptPart(removed, encoded.vault) }
        val replayed = bytes.copyOfRange(0, b.first) + bytes.copyOfRange(a.first, a.last + 1) +
            bytes.copyOfRange(b.last + 1, bytes.size)
        assertAppError(AppError.CorruptedData) { decryptPart(replayed, encoded.vault) }
    }

    @Test fun `truncation anywhere is rejected`() {
        val encoded = encodeObject(payload(CHUNK + 5))
        val bytes = encoded.parts.single()
        for (length in listOf(0, 3, 11, 60, 200, bytes.size / 2, bytes.size - 41, bytes.size - 1)) {
            assertAppError(AppError.CorruptedData, AppError.MissingChunk) {
                decryptPart(bytes.copyOf(length), encoded.vault)
            }
        }
        assertAppError(AppError.CorruptedData) { decryptPart(bytes + 0, encoded.vault) }
    }

    @Test fun `a chunk substituted from another object under the same vault is rejected`() {
        val vault = VaultKey.generate()
        val one = encodeObject(payload(CHUNK, 1), vault)
        val two = encodeObject(payload(CHUNK, 2), vault)
        val target = one.parts.single()
        val record = chunkRecords(target).single()
        val donorRecord = chunkRecords(two.parts.single()).single()
        val forged = target.copyOfRange(0, record.first) +
            two.parts.single().copyOfRange(donorRecord.first, donorRecord.last + 1) +
            target.copyOfRange(record.last + 1, target.size)
        assertAppError(AppError.CorruptedData) { decryptPart(forged, vault) }
    }

    @Test fun `missing reordered replayed or substituted parts are rejected without plaintext`() {
        val vault = VaultKey.generate()
        val encoded = encodeObject(payload(5 * CHUNK), vault, chunksPerPart = 2)
        val other = encodeObject(payload(5 * CHUNK, 99), vault, chunksPerPart = 2)
        val (p0, p1, p2) = encoded.parts
        assertRestoreFailsCleanly(encoded, files(encoded, listOf(p0, p1)), AppError.MissingChunk)
        assertRestoreFailsCleanly(encoded, files(encoded, listOf(p1, p0, p2)), AppError.CorruptedData)
        assertRestoreFailsCleanly(encoded, files(encoded, listOf(p0, p0, p2)), AppError.CorruptedData)
        assertRestoreFailsCleanly(encoded, files(encoded, listOf(p0, other.parts[1], p2)), AppError.CorruptedData)
        assertRestoreFailsCleanly(encoded, listOf(File(folder.root, "absent")), AppError.MissingChunk)
    }

    @Test fun `interrupted decryption leaves no plaintext behind`() {
        val encoded = encodeObject(payload(6 * CHUNK), chunksPerPart = 3)
        val parts = files(encoded)
        val directory = folder.newFolder()
        var chunks = 0
        class Cancelled : RuntimeException()
        val result = runCatching {
            ObjectDecryptor.decryptToFile(
                parts, encoded.vault, encoded.objectId, encoded.plaintext.size.toLong(), encoded.sha256,
                File(directory, "video.mp4"),
            ) { if (++chunks == 4) throw Cancelled() }
        }
        assertTrue(result.exceptionOrNull() is Cancelled)
        assertEquals(0, directory.list()!!.size)
    }

    @Test fun `tampered later part removes plaintext of earlier verified parts`() {
        val encoded = encodeObject(payload(4 * CHUNK), chunksPerPart = 2)
        val bad = encoded.parts[1].copyOf().also { it[it.size - 60] = (it[it.size - 60] + 1).toByte() }
        assertRestoreFailsCleanly(encoded, files(encoded, listOf(encoded.parts[0], bad)), AppError.CorruptedData)
    }

    @Test fun `whole file hash mismatch is rejected`() {
        val encoded = encodeObject(payload(100))
        val directory = folder.newFolder()
        assertAppError(AppError.CorruptedData) {
            ObjectDecryptor.decryptToFile(
                files(encoded), encoded.vault, encoded.objectId, 100, "0".repeat(64), File(directory, "x"),
            )
        }
        assertFalse(File(directory, "x").exists())
    }

    @Test fun `stale partial files from a killed process are removed`() {
        val directory = folder.newFolder()
        File(directory, "a.jpg.partial").writeText("plaintext")
        File(directory, "keep.jpg").writeText("ok")
        assertEquals(1, ObjectDecryptor.deleteStalePartials(directory))
        assertEquals(listOf("keep.jpg"), directory.list()!!.toList())
    }

    @Test fun `source modified during encryption is detected`() {
        val data = payload(CHUNK)
        val spec = PartSpec(ContainerType.MEDIA_PART, ContainerCategory.PHOTO, ByteArray(16), 0, data.size.toLong(), CHUNK.toLong(), CHUNK)
        assertAppError(AppError.MediaModified) {
            ContainerWriter().write(
                spec, VaultKey.generate(), emptyList(), ByteArray(1), ByteArrayInputStream(payload(CHUNK, 8)),
                ByteArrayOutputStream(), Hashing.sha256Hex(data),
            )
        }
        assertAppError(AppError.MediaModified) {
            ContainerWriter().write(
                spec, VaultKey.generate(), emptyList(), ByteArray(1), ByteArrayInputStream(data.copyOf(10)),
                ByteArrayOutputStream(),
            )
        }
    }

    @Test fun `nonces and data keys never repeat across chunks parts and re-encryption`() {
        val issued = ArrayList<String>()
        val recording = RandomSource { count -> SecureRandomSource.nextBytes(count).also { issued += "$count:${it.hex()}" } }
        val vault = VaultKey.generate()
        val data = payload(40 * CHUNK)
        val id = ByteArray(16) { 3 }
        val first = encodeObject(data, vault, chunksPerPart = 8, objectId = id, writer = ContainerWriter(recording))
        val second = encodeObject(data, vault, chunksPerPart = 8, objectId = id, writer = ContainerWriter(recording))

        val nonces = (first.parts + second.parts).flatMap { part ->
            val header = SealedHeader.read(ByteArrayInputStream(part))
            val chunkNonces = chunkRecords(part).map { part.copyOfRange(it.first + 8, it.first + 20).hex() }
            chunkNonces + header.metadataNonce.hex() + header.header.dataKeyNonce.hex()
        }
        assertEquals(nonces.size, nonces.toSet().size)
        val dataKeys = issued.filter { it.startsWith("32:") }
        assertEquals(first.parts.size + second.parts.size, dataKeys.toSet().size)
        assertFalse(first.parts[0].contentEquals(second.parts[0]))
    }

    @Test fun `ciphertext exposes neither metadata nor content`() {
        val marker = "SECRET-PLAINTEXT-MARKER".repeat(20).toByteArray()
        val encoded = encodeObject(marker, metadata = "{\"displayName\":\"IMG_holiday.jpg\"}".toByteArray())
        val text = encoded.parts.single().toString(Charsets.ISO_8859_1)
        assertFalse(text.contains("SECRET-PLAINTEXT"))
        assertFalse(text.contains("IMG_holiday"))
    }

    @Test fun `unknown format version is reported as unsupported`() {
        val bytes = encodeObject(payload(10)).parts.single().copyOf()
        bytes[5] = 2
        assertAppError(AppError.UnsupportedFormat(2)) { decryptPart(bytes, VaultKey.generate()) }
    }

    @Test fun `expected identity guards against a different valid object`() {
        val encoded = encodeObject(payload(10))
        assertAppError(AppError.CorruptedData) {
            ContainerReader.decrypt(
                ByteArrayInputStream(encoded.parts[0]), encoded.vault, ByteArrayOutputStream(),
                ExpectedPart(ByteArray(16), 0, ContainerType.MEDIA_PART),
            )
        }
    }
}
