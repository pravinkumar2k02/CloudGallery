package app.ptgallery.crypto

import app.ptgallery.common.io.hexToBytes
import app.ptgallery.common.io.toHex
import app.ptgallery.common.telegram.RemoteNaming
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The reverse of [InteropFixtureTest]: files written by the Rust code in `windows/ptg-core` (the
 * Windows app's upload) must open with this implementation. They are checked in, written by
 * `writer_interop.rs` with the key of the `main` fixture vault, and are read here the way the
 * phone reads parts it did not make: by the file name, by the first 64 KiB for the header and
 * metadata, and by a full authenticated decryption.
 */
class RustWrittenFixtureTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun `parts written by the Windows app open with the phone's code`() {
        val root = File("../windows/ptg-core/tests/fixtures")
        val dir = File(root, "rust-written")
        assumeTrue("Rust-written fixtures not present in this checkout", File(dir, "manifest.json").isFile)

        val main = Json.parseToJsonElement(File(root, "manifest.json").readText()).jsonObject
            .getValue("vaults").jsonArray.map { it.jsonObject }.first { it.getValue("name").jsonPrimitive.content == "main" }
        val passphrase = buildString { main.getValue("passphraseCodePoints").jsonArray.forEach { appendCodePoint(it.jsonPrimitive.int) } }

        val written = Json.parseToJsonElement(File(dir, "manifest.json").readText()).jsonObject
        val objects = written.getValue("objects").jsonArray.map { it.jsonObject }
        assertTrue("several objects were written", objects.size >= 5)

        var vault: VaultKey? = null
        for (item in objects) {
            val label = item.getValue("label").jsonPrimitive.content
            val objectId = item.getValue("objectId").jsonPrimitive.content
            val partNames = item.getValue("parts").jsonArray.map { it.jsonPrimitive.content }
            val hasPreview = item.getValue("hasPreview").jsonPrimitive.boolean
            assertEquals(label, item.getValue("partCount").jsonPrimitive.int, partNames.size)

            partNames.forEachIndexed { index, name ->
                // The name is one the phone recognises as part of that object.
                val parsed = RemoteNaming.parse(name) as RemoteNaming.Parsed.MediaPart
                assertEquals(label, objectId, parsed.objectId)
                assertEquals(label, index, parsed.partIndex)

                // Recovery reads only the first 64 KiB: header and metadata (with the preview) must fit.
                val bytes = File(dir, name).readBytes()
                val prefix = bytes.copyOf(minOf(bytes.size, 64 * 1024))
                val required = PtgPrefix.requiredLength(prefix)
                assertNotNull("$label part $index: header and metadata fit in 64 KiB", required)
                assertTrue(required!! <= prefix.size)

                // SealedHeader.read also checks that the header is exactly as this side would encode it.
                val sealed = SealedHeader.read(prefix.inputStream())
                assertEquals(objectId, sealed.header.objectId.toHex())
                assertEquals(index, sealed.header.partIndex)
                assertEquals(partNames.size, sealed.header.partCount)
                assertEquals(ContainerType.MEDIA_PART, sealed.header.type)
                assertTrue("the vault's key slots travel in every part", sealed.header.keySlots.isNotEmpty())

                val key = vault ?: KeySlots().unlock(sealed.header.vaultId, sealed.header.keySlots, RecoverySecret.Passphrase(passphrase))
                    .also { vault = it }
                // The slots copied into the new part still open with the passphrase.
                KeySlots().unlock(sealed.header.vaultId, sealed.header.keySlots, RecoverySecret.Passphrase(passphrase))

                val described = CatalogObject.decodeFromPart(ContainerReader.openMetadata(sealed, key))
                assertTrue(described.isStructurallyValid())
                assertEquals(objectId, described.objectId)
                assertEquals(partNames.size, described.partCount)
                assertEquals(item.getValue("kind").jsonPrimitive.content, described.kind.name)
                assertEquals(item.getValue("size").jsonPrimitive.content.toLong(), described.plaintextSize)
                assertEquals(item.getValue("sha256").jsonPrimitive.content, described.plaintextSha256)
                assertEquals(item.getValue("chunkSize").jsonPrimitive.int, described.chunkSize)
                assertEquals(item.getValue("partPlaintextSize").jsonPrimitive.content.toLong(), described.partPlaintextSize)
                assertEquals(item.getValue("displayName").jsonPrimitive.content, described.metadata.displayName)
                assertEquals(item.getValue("albumName").jsonPrimitive.content, described.metadata.albumName)
                assertEquals(1_750_000_000_000L, described.metadata.dateTakenMs)
                assertEquals(640, described.metadata.width)
                if (index == 0 && hasPreview) {
                    assertNotNull("$label keeps its preview in the first part", described.preview?.decode())
                } else {
                    assertNull("$label part $index has no preview", described.preview)
                }
            }

            // Every part, every chunk, the integrity code and the whole-file hash.
            val out = File(folder.root, "$label.bin")
            ObjectDecryptor.decryptToFile(
                partNames.map { File(dir, it) }, vault!!, objectId.hexToBytes(),
                item.getValue("size").jsonPrimitive.content.toLong(), item.getValue("sha256").jsonPrimitive.content, out,
            )
            assertArrayEquals(label, File(dir, item.getValue("plaintext").jsonPrimitive.content).readBytes(), out.readBytes())
        }
    }
}
