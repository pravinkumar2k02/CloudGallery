package app.ptgallery.crypto

import app.ptgallery.common.error.AppError
import app.ptgallery.common.io.toHex
import app.ptgallery.common.model.MediaKind
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Albums and embedded thumbnails, added in 1.1.0 without breaking the 1.0.0 format. */
class CatalogExtensionsTest {
    @get:Rule val folder = TemporaryFolder()

    private fun jpeg(size: Int) = ByteArray(size).also {
        it[0] = 0xFF.toByte(); it[1] = 0xD8.toByte(); it[2] = 0xFF.toByte()
    }

    private fun described(preview: EmbeddedPreview?) = CatalogObject(
        objectId = "0".repeat(31) + "1", version = 1, kind = MediaKind.PHOTO, plaintextSize = 100,
        plaintextSha256 = "a".repeat(64), chunkSize = CHUNK, partPlaintextSize = CHUNK.toLong(), partCount = 1,
        metadata = MediaMetadata("IMG_secret.jpg", "image/jpeg", albumName = "Trips", albumId = "b".repeat(32)),
        createdAtMs = 1, preview = preview,
    )

    @Test fun `every embedded thumbnail has the same length whatever the picture`() {
        val small = described(EmbeddedPreview.of(jpeg(20), 32, 32)).encodeForPart()
        val large = described(EmbeddedPreview.of(jpeg(EmbeddedPreview.MAX_JPEG_BYTES), 320, 240)).encodeForPart()
        assertEquals("size must not leak what the picture looks like", small.size, large.size)
    }

    @Test fun `a part header with a thumbnail fits what older versions read and decodes back`() {
        val picture = jpeg(EmbeddedPreview.MAX_JPEG_BYTES)
        val metadata = described(EmbeddedPreview.of(picture, 320, 240)).encodeForPart()
        val part = encodeObject(payload(100), metadata = metadata).parts.single()
        val length = PtgPrefix.requiredLength(part.copyOf(64))
            ?: PtgPrefix.requiredLength(part.copyOf(8 * 1024))!!
        assertTrue("1.0.0 reads the first 64 KiB, header was $length", length <= 64 * 1024)
        // Exactly that prefix is enough to read and authenticate the description.
        val sealed = SealedHeader.read(ByteArrayInputStream(part.copyOf(length)))
        assertEquals(length, PtgPrefix.requiredLength(part.copyOf(length)))
        assertNotNull(sealed.metadataCiphertext)
    }

    @Test fun `the thumbnail travels only inside the encrypted header`() {
        val vault = VaultKey.generate()
        val metadata = described(EmbeddedPreview.of(jpeg(500), 32, 32)).encodeForPart()
        val part = encodeObject(payload(100), vault = vault, metadata = metadata).parts.single()
        val text = part.toString(Charsets.ISO_8859_1)
        assertTrue("IMG_secret" !in text && "Trips" !in text && "b".repeat(32) !in text)
        val sealed = SealedHeader.read(ByteArrayInputStream(part))
        val decoded = CatalogObject.decodeFromPart(ContainerReader.openMetadata(sealed, vault))
        assertArrayEquals(jpeg(500), decoded.preview!!.decode())
    }

    @Test fun `a damaged or oversized thumbnail is ignored rather than trusted`() {
        assertNull(EmbeddedPreview("not base64!", 1, 1).decode())
        assertNull(EmbeddedPreview(java.util.Base64.getEncoder().encodeToString(ByteArray(100)), 1, 1).decode())
    }

    @Test fun `prefix length is rejected for something that is not a container`() {
        assertNull(PtgPrefix.requiredLength(ByteArray(4)))
        assertAppError(AppError.CorruptedData) { PtgPrefix.requiredLength(ByteArray(64)) }
    }

    @Test fun `albums survive sealing and opening, and old indexes without them still open`() {
        val vault = VaultKey.generate()
        val objectId = "c".repeat(32)
        val entry = described(null).copy(
            objectId = objectId,
            parts = listOf(CatalogPart(0, 1, 2, "r", "u", "ptg_x.ptg", 10, "")),
        )
        val album = CatalogAlbum("d".repeat(32), "Trips", "DCIM/Trips/", 1, 2, listOf(objectId))
        val catalog = Catalog(vaultId = vault.id.toHex(), sequence = 1, createdAtMs = 1, objects = listOf(entry), albums = listOf(album))
        val file = File(folder.root, "catalog.ptg")
        file.outputStream().use { CatalogCodec.seal(catalog, vault, emptyList(), it) }
        assertEquals(listOf(album), CatalogCodec.open(file, vault).catalog.albums)

        // What 1.0.0 wrote: no albums, preview or album ids at all.
        val old = """{"schema":1,"vaultId":"${vault.id.toHex()}","sequence":2,"createdAtMs":1,"objects":[],"objectCount":0}"""
        val compressed = ByteArrayOutputStream()
        GZIPOutputStream(compressed).use { it.write(old.toByteArray()) }
        val oldFile = File(folder.root, "old.ptg")
        oldFile.outputStream().use { output ->
            val bytes = compressed.toByteArray()
            val spec = PartSpec(
                ContainerType.CATALOG, ContainerCategory.CATALOG, SecureRandomSource.nextBytes(16), 0,
                bytes.size.toLong(), PtgFormat.DEFAULT_CHUNK_BYTES.toLong(),
            )
            ContainerWriter().write(spec, vault, emptyList(), ByteArray(0), ByteArrayInputStream(bytes), output)
        }
        assertTrue(CatalogCodec.open(oldFile, vault).catalog.albums.isEmpty())
    }

    @Test fun `ids for albums made before ids existed are stable and distinct`() {
        val camera = CatalogAlbum.legacyId("DCIM/Camera/", "Camera")
        assertEquals(camera, CatalogAlbum.legacyId("DCIM/Camera/", "Camera"))
        assertNotEquals(camera, CatalogAlbum.legacyId("Pictures/Camera/", "Camera"))
        assertTrue(CatalogAlbum.isValidId(camera))
        assertTrue(!CatalogAlbum.isValidId("../etc") && !CatalogAlbum.isValidId("") && !CatalogAlbum.isValidId("G".repeat(32)))
    }
}
