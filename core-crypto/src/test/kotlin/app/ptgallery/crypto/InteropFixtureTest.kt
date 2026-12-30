package app.ptgallery.crypto

import app.ptgallery.common.io.Hashing
import app.ptgallery.common.io.hexToBytes
import app.ptgallery.common.io.toHex
import app.ptgallery.common.model.MediaKind
import app.ptgallery.common.telegram.RemoteNaming
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Golden files shared with the Rust reader in `windows/ptg-core` (the Windows viewer).
 *
 * They are written by [FixtureWriter] only when `-Pptg.fixtures.out=<dir>` is given, with
 * seeded randomness so the output is reproducible, and are then checked in. Both
 * implementations open the same bytes on every test run, so a change to the container format
 * that one side misses fails a build instead of silently making backups unreadable.
 */
class InteropFixtureTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun `writes the shared fixtures when asked`() {
        val target = System.getProperty("ptg.fixtures.out").orEmpty()
        assumeTrue("pass -Pptg.fixtures.out=<dir> to regenerate the fixtures", target.isNotBlank())
        FixtureWriter(File(target)).writeAll()
    }

    @Test fun `writes the demo vault when asked`() {
        val out = System.getProperty("ptg.demo.out").orEmpty()
        val media = System.getProperty("ptg.demo.media").orEmpty()
        assumeTrue(
            "pass -Pptg.demo.out=<dir> -Pptg.demo.media=<dir> to build the Windows viewer's demo vault",
            out.isNotBlank() && media.isNotBlank(),
        )
        DemoVaultWriter(File(out), File(media)).write()
    }

    @Test fun `the checked in fixtures open with this implementation too`() {
        val root = File("../windows/ptg-core/tests/fixtures")
        assumeTrue("fixtures not present in this checkout", File(root, "manifest.json").isFile)
        val manifest = Json.parseToJsonElement(File(root, "manifest.json").readText()).jsonObject
        val vaults = manifest.getValue("vaults").jsonArray.map { it.jsonObject }
        assertTrue(vaults.isNotEmpty())

        for (entry in vaults) {
            val dir = File(root, entry.getValue("directory").jsonPrimitive.content)
            val vaultId = entry.getValue("vaultId").jsonPrimitive.content
            val passphrase = codePointsToString(entry.getValue("passphraseCodePoints").jsonArray)
            val firstPart = dir.listFiles { f -> f.name.startsWith("ptg_") }!!.sortedBy { it.name }.first()
            val header = SealedHeader.read(firstPart.inputStream().buffered()).header
            assertEquals(vaultId, header.vaultId.toHex())
            if (!entry.getValue("portable").jsonPrimitive.boolean) {
                assertTrue("a device-bound backup carries no portable key slot", header.keySlots.isEmpty())
                continue
            }

            val vault = KeySlots().unlock(header.vaultId, header.keySlots, RecoverySecret.Passphrase(passphrase))
            entry["recoveryKey"]?.jsonPrimitive?.content?.let { text ->
                val key = RecoveryKey.parse(text)!!
                val byKey = KeySlots().unlock(header.vaultId, header.keySlots, RecoverySecret.Key(key))
                assertArrayEquals(vault.exportMasterKey(), byKey.exportMasterKey())
            }

            val catalogName = entry["catalog"]?.jsonPrimitive?.content
            if (catalogName != null) {
                val opened = CatalogCodec.open(File(dir, catalogName), vault)
                assertEquals(entry.getValue("catalogSequence").jsonPrimitive.content.toLong(), opened.catalog.sequence)
            }

            for (item in entry.getValue("objects").jsonArray.map { it.jsonObject }) {
                val objectId = item.getValue("objectId").jsonPrimitive.content
                val parts = item.getValue("parts").jsonArray.map { File(dir, it.jsonPrimitive.content) }
                val expected = File(dir, item.getValue("plaintext").jsonPrimitive.content).readBytes()
                val out = File(folder.root, "$vaultId-$objectId.bin")
                ObjectDecryptor.decryptToFile(
                    parts, vault, objectId.hexToBytes(), expected.size.toLong(),
                    item.getValue("sha256").jsonPrimitive.content, out,
                )
                assertArrayEquals("object $objectId", expected, out.readBytes())
            }
        }
    }

    private fun codePointsToString(array: JsonArray): String =
        buildString { array.forEach { appendCodePoint(it.jsonPrimitive.int) } }
}

/** Reproducible randomness: SHA-256 in counter mode over a label. */
private class SeededRandom(private val label: String) : RandomSource {
    private var counter = 0L

    override fun nextBytes(count: Int): ByteArray {
        val out = ByteArrayOutputStream(count + 32)
        while (out.size() < count) {
            out.write(MessageDigest.getInstance("SHA-256").digest("ptg-fixture/$label/${counter++}".toByteArray(Charsets.UTF_8)))
        }
        return out.toByteArray().copyOf(count)
    }
}

private class FixtureWriter(private val root: File) {
    private val json = Json { prettyPrint = true }

    fun writeAll() {
        root.mkdirs()
        val vaults = buildJsonArray {
            add(writeMainVault())
            add(writeLanesVault())
            add(writeBoundVault())
        }
        val manifest = buildJsonObject {
            put("note", "Written by InteropFixtureTest in core-crypto. Test secrets only; never used for real data.")
            put("format", 1)
            put("vaults", vaults)
        }
        File(root, "manifest.json").writeText(json.encodeToString(JsonElement.serializer(), manifest) + "\n")
    }

    /** Passphrase and recovery slots, a catalog, multi-part video, a replaced version and a tombstone. */
    private fun writeMainVault(): JsonObject {
        val random = SeededRandom("main")
        val directory = File(root, "main").also { it.deleteRecursively(); it.mkdirs() }
        val vault = VaultKey.generate(random)
        // Written decomposed on purpose: NFKC must turn "e" + U+0301 into "é" and the ligature and
        // circled digit into plain letters, or the Rust side derives a different key.
        val passphrase = "Café ① ﬁnal pass phrase"
        val recovery = RecoveryKey.generate(random)
        val kdf = Argon2Settings(KdfLimits.MIN_MEMORY_KIB, KdfLimits.MIN_ITERATIONS, 1)
        val slotMaker = KeySlots(Argon2id, random)
        val slots = listOf(slotMaker.passphraseSlot(vault, passphrase, kdf), slotMaker.recoveryKeySlot(vault, recovery))
        val objects = Objects(directory, vault, slots, random)

        val photoV1 = objects.write(
            "photo-v1", MediaKind.PHOTO, jpeg(160, 120, 1, 0.85f), "IMG_0001.jpg", "image/jpeg",
            preview = jpegPreview(1), albumName = "Camera", dateTaken = 1_700_000_000_000,
        )
        val photoV2 = objects.write(
            "photo-v2", MediaKind.PHOTO, jpeg(200, 150, 2, 0.9f), "IMG_0001_edit.jpg", "image/jpeg",
            preview = jpegPreview(2), albumName = "Camera", dateTaken = 1_700_000_500_000,
            version = 2, previous = photoV1.objectId,
        )
        val video = objects.write(
            "video-1", MediaKind.VIDEO, fakeVideo(20_000), "VID_0002.mp4", "video/mp4",
            preview = jpegPreview(3), albumName = "Holiday ☀ été", dateTaken = 1_701_000_000_000,
            durationMs = 12_345, width = 1920, height = 1080,
        )
        val empty = objects.write(
            "empty-1", MediaKind.PHOTO, ByteArray(0), "empty.jpg", "image/jpeg", preview = null,
            albumName = "", dateTaken = 0,
        )
        val removed = objects.write(
            "removed-1", MediaKind.PHOTO, jpeg(64, 48, 4, 0.8f), "IMG_gone.jpg", "image/jpeg",
            preview = null, albumName = "Camera", dateTaken = 1_699_000_000_000, keepFiles = false,
        )

        val catalog = Catalog(
            vaultId = vault.id.toHex(),
            sequence = 7,
            createdAtMs = 1_767_000_000_000,
            previousSha256 = "ab".repeat(32),
            objects = listOf(photoV1, photoV2, video, empty, removed),
            tombstones = listOf(Tombstone(removed.objectId, 1_766_000_000_000)),
            people = listOf(CatalogPerson("Asha", listOf(photoV2.objectId))),
            albums = listOf(
                CatalogAlbum(
                    CatalogAlbum.legacyId("DCIM/Camera/", "Camera"), "Camera", "DCIM/Camera/", 1, 2,
                    listOf(photoV1.objectId, photoV2.objectId, removed.objectId).sorted(),
                ),
                CatalogAlbum("c".repeat(32), "Holiday ☀ été", "Pictures/Holiday/", 3, 4, listOf(video.objectId)),
            ),
        )
        val catalogName = RemoteNaming.catalogFileName(vault.id.toHex(), catalog.sequence, random.nextBytes(8).toHex())
        File(directory, catalogName).outputStream().use { CatalogCodec.seal(catalog, vault, slots, it, ContainerWriter(random), random) }

        return vaultEntry("main", directory, vault, passphrase, recovery, kdf, catalogName, catalog.sequence, objects.written)
    }

    /** A second vault whose passphrase slot uses four lanes and more passes than the usual one. */
    private fun writeLanesVault(): JsonObject {
        val random = SeededRandom("lanes")
        val directory = File(root, "lanes").also { it.deleteRecursively(); it.mkdirs() }
        val vault = VaultKey.generate(random)
        val passphrase = "lanes über secret 1234567890"
        val kdf = Argon2Settings(20 * 1024, 3, 2)
        val slots = listOf(KeySlots(Argon2id, random).passphraseSlot(vault, passphrase, kdf))
        val objects = Objects(directory, vault, slots, random)
        objects.write(
            "lanes-photo", MediaKind.PHOTO, jpeg(96, 72, 5, 0.8f), "lanes.jpg", "image/jpeg",
            preview = jpegPreview(5), albumName = "Lanes", dateTaken = 1_650_000_000_000,
        )
        return vaultEntry("lanes", directory, vault, passphrase, null, kdf, null, 0, objects.written)
    }

    /** A "device-bound" backup: its headers carry no portable key slot, so only its own phone can open it. */
    private fun writeBoundVault(): JsonObject {
        val random = SeededRandom("bound")
        val directory = File(root, "bound").also { it.deleteRecursively(); it.mkdirs() }
        val vault = VaultKey.generate(random)
        val objects = Objects(directory, vault, emptyList(), random)
        objects.write(
            "bound-photo", MediaKind.PHOTO, jpeg(64, 48, 6, 0.8f), "bound.jpg", "image/jpeg",
            preview = null, albumName = "", dateTaken = 0,
        )
        return vaultEntry("bound", directory, vault, "unused", null, null, null, 0, objects.written, portable = false)
    }

    private fun vaultEntry(
        name: String,
        directory: File,
        vault: VaultKey,
        passphrase: String,
        recovery: ByteArray?,
        kdf: Argon2Settings?,
        catalogName: String?,
        sequence: Long,
        written: List<WrittenObject>,
        portable: Boolean = true,
    ): JsonObject = buildJsonObject {
        put("name", name)
        put("portable", portable)
        put("directory", directory.name)
        put("vaultId", vault.id.toHex())
        putJsonArray("passphraseCodePoints") { passphrase.codePoints().forEach { add(JsonPrimitive(it)) } }
        if (recovery != null) put("recoveryKey", RecoveryKey.format(recovery))
        if (kdf != null) {
            put("argon2MemoryKiB", kdf.memoryKiB)
            put("argon2Iterations", kdf.iterations)
            put("argon2Parallelism", kdf.parallelism)
        }
        if (catalogName != null) {
            put("catalog", catalogName)
            put("catalogSequence", sequence)
        }
        put(
            "objects",
            buildJsonArray {
                written.forEach { item ->
                    add(
                        buildJsonObject {
                            put("label", item.label)
                            put("objectId", item.entry.objectId)
                            put("kind", item.entry.kind.name)
                            put("displayName", item.entry.metadata.displayName)
                            put("size", item.entry.plaintextSize)
                            put("sha256", item.entry.plaintextSha256)
                            put("chunkSize", item.entry.chunkSize)
                            put("hasPreview", item.entry.preview != null)
                            put("plaintext", item.plaintextFile)
                            put("parts", buildJsonArray { item.partFiles.forEach { add(JsonPrimitive(it)) } })
                        },
                    )
                }
            },
        )
    }

    private fun jpeg(width: Int, height: Int, seed: Int, quality: Float): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val noise = java.util.Random(seed.toLong())
        for (y in 0 until height) {
            for (x in 0 until width) {
                val red = (x * 255 / width + seed * 20) % 256
                val green = y * 255 / height
                val blue = (x + y + noise.nextInt(24)) % 256
                image.setRGB(x, y, (red shl 16) or (green shl 8) or blue)
            }
        }
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val params = writer.defaultWriteParam.apply {
            compressionMode = ImageWriteParam.MODE_EXPLICIT
            compressionQuality = quality
        }
        val out = ByteArrayOutputStream()
        ImageIO.createImageOutputStream(out).use { stream ->
            writer.output = stream
            writer.write(null, IIOImage(image, null, null), params)
        }
        writer.dispose()
        return out.toByteArray()
    }

    private fun jpegPreview(seed: Int): EmbeddedPreview = EmbeddedPreview.of(jpeg(48, 36, seed, 0.6f), 48, 36)

    /** An MP4-looking file: an `ftyp` box followed by seeded noise. */
    private fun fakeVideo(size: Int): ByteArray {
        val bytes = SeededRandom("video-body").nextBytes(size)
        val header = byteArrayOf(0, 0, 0, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte())
        header.copyInto(bytes)
        return bytes
    }
}

private class WrittenObject(val label: String, val entry: CatalogObject, val plaintextFile: String, val partFiles: List<String>)

/** Writes media objects, by default as 4 KiB chunks in two-chunk parts so even small files cross part boundaries. */
private class Objects(
    private val directory: File,
    private val vault: VaultKey,
    private val slots: List<KeySlot>,
    private val random: SeededRandom,
    private val chunk: Int = PtgFormat.MIN_CHUNK_BYTES,
    private val partChunks: Int = 2,
    private val keepPlaintext: Boolean = true,
) {
    val written = ArrayList<WrittenObject>()
    private val writer = ContainerWriter(random)
    private var messageCounter = 1000L

    @Suppress("LongParameterList")
    fun write(
        label: String,
        kind: MediaKind,
        plaintext: ByteArray,
        displayName: String,
        mimeType: String,
        preview: EmbeddedPreview?,
        albumName: String,
        dateTaken: Long,
        version: Int = 1,
        previous: String? = null,
        durationMs: Long = 0,
        width: Int = 0,
        height: Int = 0,
        keepFiles: Boolean = true,
        favorite: Boolean = label == "photo-v2",
        relativePath: String = if (albumName.isEmpty()) "" else "DCIM/$albumName/",
    ): CatalogObject {
        val partSize = chunk.toLong() * partChunks
        val objectId = random.nextBytes(16)
        val objectHex = objectId.toHex()
        val category = if (kind == MediaKind.PHOTO) ContainerCategory.PHOTO else ContainerCategory.VIDEO
        val probe = PartSpec(ContainerType.MEDIA_PART, category, objectId, 0, plaintext.size.toLong(), partSize, chunk)
        val base = CatalogObject(
            objectId = objectHex, version = version, previousObjectId = previous, kind = kind,
            plaintextSize = plaintext.size.toLong(), plaintextSha256 = Hashing.sha256Hex(plaintext), chunkSize = chunk,
            partPlaintextSize = partSize, partCount = probe.partCount,
            metadata = MediaMetadata(
                displayName = displayName, mimeType = mimeType, relativePath = relativePath,
                albumName = albumName, dateTakenMs = dateTaken, dateModifiedMs = dateTaken, width = width, height = height,
                durationMs = durationMs, favorite = favorite,
            ),
            createdAtMs = 1_766_000_000_000 + written.size,
        )

        val plaintextFile = "$label.bin"
        val partFiles = ArrayList<String>()
        val parts = ArrayList<CatalogPart>()
        for (index in 0 until base.partCount) {
            val spec = PartSpec(ContainerType.MEDIA_PART, category, objectId, index, plaintext.size.toLong(), partSize, chunk)
            val name = RemoteNaming.mediaFileName(objectHex, index, random.nextBytes(8).toHex())
            val description = base.copy(preview = if (index == 0) preview else null).encodeForPart()
            val out = ByteArrayOutputStream()
            val result = writer.write(
                spec, vault, slots, description, ByteArrayInputStream(plaintext, spec.partOffset.toInt(), spec.partLength.toInt()), out,
            )
            if (keepFiles) File(directory, name).writeBytes(out.toByteArray())
            partFiles += name
            parts += CatalogPart(
                index = index, chatId = 777_000_123, messageId = (messageCounter++) shl 20, remoteFileId = "rf_${label}_$index",
                uniqueId = "uq_${label}_$index", fileName = name, ciphertextSize = result.ciphertextSize,
                ciphertextSha256 = result.ciphertextSha256,
            )
        }
        val entry = base.copy(parts = parts, preview = null)
        if (keepFiles) {
            if (keepPlaintext) File(directory, plaintextFile).writeBytes(plaintext)
            written += WrittenObject(label, entry.copy(preview = preview), plaintextFile, partFiles)
        }
        return entry
    }
}


/**
 * A realistic vault for trying the Windows viewer: real pictures and a real video from
 * `windows/viewer/examples/make_demo_media.rs`, 1 MiB chunks like the phone writes, albums,
 * favourites, a replaced version, a deleted item, two catalog generations and two uploads that are
 * newer than the newest catalog. Test secrets only.
 */
private class DemoVaultWriter(private val out: File, private val media: File) {
    private val json = Json { prettyPrint = true }

    fun write() {
        val directory = File(out, "vault").also { it.deleteRecursively(); it.mkdirs() }
        val random = SeededRandom("demo-vault")
        val vault = VaultKey.generate(random)
        val passphrase = "cloud gallery demo"
        val recovery = RecoveryKey.generate(random)
        val kdf = Argon2Settings(64 * 1024, 3, 2)
        val slotMaker = KeySlots(Argon2id, random)
        val slots = listOf(slotMaker.passphraseSlot(vault, passphrase, kdf), slotMaker.recoveryKeySlot(vault, recovery))
        val objects = Objects(directory, vault, slots, random, chunk = PtgFormat.DEFAULT_CHUNK_BYTES, partChunks = 2, keepPlaintext = false)

        val day = 86_400_000L
        val start = 1_740_823_200_000L // 2025-03-01
        val photos = (1..8).map { File(media, "photo$it.jpg").readBytes() }
        val items = ArrayList<CatalogObject>()
        for (i in 0 until 40) {
            val bytes = photos[i % photos.size]
            val image = ImageIO.read(ByteArrayInputStream(bytes))
            val album = when {
                i in 10..17 -> "Holiday"
                i % 5 == 0 -> "Family"
                else -> "Camera"
            }
            val taken = start + i * 11 * day + (i % 7) * 3_600_000L
            items += objects.write(
                "photo-$i", MediaKind.PHOTO, bytes, "IMG_%04d.jpg".format(1000 + i), "image/jpeg",
                preview = thumbnail(bytes), albumName = album, dateTaken = taken,
                width = image.width, height = image.height, favorite = i % 7 == 3,
            )
        }
        val png = File(media, "graphic.png").readBytes()
        items += objects.write(
            "screenshot", MediaKind.PHOTO, png, "Screenshot_2025.png", "image/png",
            preview = thumbnail(photos[2]), albumName = "Screenshots", dateTaken = start + 200 * day,
            width = 640, height = 480, relativePath = "Pictures/Screenshots/",
        )
        val clip = File(media, "clip.mp4").readBytes()
        items += objects.write(
            "video-holiday", MediaKind.VIDEO, clip, "VID_20250612.mp4", "video/mp4",
            preview = thumbnail(photos[0]), albumName = "Holiday", dateTaken = start + 104 * day,
            durationMs = 3_000, width = 640, height = 360,
        )
        items += objects.write(
            "video-camera", MediaKind.VIDEO, clip, "VID_20250901.mp4", "video/mp4",
            preview = thumbnail(photos[4]), albumName = "Camera", dateTaken = start + 184 * day,
            durationMs = 3_000, width = 640, height = 360, favorite = true,
        )
        // A format no Windows decoder reads without extras: the viewer must fall back gracefully.
        items += objects.write(
            "heic", MediaKind.PHOTO, SeededRandom("heic-body").nextBytes(300_000), "IMG_0042.HEIC", "image/heic",
            preview = thumbnail(photos[5]), albumName = "Camera", dateTaken = start + 150 * day,
            width = 1920, height = 1080,
        )
        val edited = objects.write(
            "edit-v1", MediaKind.PHOTO, photos[6], "IMG_edit.jpg", "image/jpeg", preview = thumbnail(photos[6]),
            albumName = "Camera", dateTaken = start + 220 * day, width = 1280, height = 960,
        )
        items += edited
        items += objects.write(
            "edit-v2", MediaKind.PHOTO, photos[7], "IMG_edit (edited).jpg", "image/jpeg", preview = thumbnail(photos[7]),
            albumName = "Camera", dateTaken = start + 221 * day, width = 1000, height = 1500,
            version = 2, previous = edited.objectId, favorite = true,
        )
        val deleted = objects.write(
            "deleted", MediaKind.PHOTO, photos[1], "IMG_deleted.jpg", "image/jpeg", preview = thumbnail(photos[1]),
            albumName = "Camera", dateTaken = start + 230 * day, width = 1066, height = 1600,
        )
        items += deleted

        // Uploaded after the newest catalog was written: only the part headers know about them.
        objects.write(
            "newer-photo", MediaKind.PHOTO, photos[3], "IMG_NEWER.jpg", "image/jpeg", preview = thumbnail(photos[3]),
            albumName = "Camera", dateTaken = start + 460 * day, width = 3000, height = 800,
        )
        objects.write(
            "newer-video", MediaKind.VIDEO, clip, "VID_NEWER.mp4", "video/mp4", preview = thumbnail(photos[2]),
            albumName = "Camera", dateTaken = start + 461 * day, durationMs = 3_000, width = 640, height = 360,
        )

        val albums = items.groupBy { it.metadata.albumName }.filterKeys { it.isNotEmpty() }.map { (name, members) ->
            CatalogAlbum(
                CatalogAlbum.legacyId(members.first().metadata.relativePath, name), name, members.first().metadata.relativePath,
                start, start + 1, members.map { it.objectId }.sorted(),
            )
        }
        val tombstones = listOf(Tombstone(deleted.objectId, start + 240 * day))
        fun catalogOf(sequence: Long, listed: List<CatalogObject>) = Catalog(
            vaultId = vault.id.toHex(), sequence = sequence, createdAtMs = start + 250 * day + sequence,
            previousSha256 = null, objects = listed, tombstones = tombstones, people = emptyList(), albums = albums,
        )
        for ((sequence, listed) in listOf(11L to items.dropLast(2), 12L to items)) {
            val name = RemoteNaming.catalogFileName(vault.id.toHex(), sequence, random.nextBytes(8).toHex())
            File(directory, name).outputStream().use {
                CatalogCodec.seal(catalogOf(sequence, listed), vault, slots, it, ContainerWriter(random), random)
            }
        }

        val manifest = buildJsonObject {
            put("note", "Demo vault for the Windows viewer. Test secrets only; never used for real data.")
            put("vaultId", vault.id.toHex())
            put("passphrase", passphrase)
            put("recoveryKey", RecoveryKey.format(recovery))
            put("catalogSequence", 12)
            put("listedObjects", items.size)
            put("visibleObjects", items.size - 1 - 1 + 2) // minus the replaced version and the deleted item, plus the two unlisted uploads
        }
        File(out, "manifest.json").writeText(json.encodeToString(JsonElement.serializer(), manifest) + "\n")
    }

    /** A 160-pixel JPEG small enough for the 30 KB preview slot. */
    private fun thumbnail(jpegBytes: ByteArray): EmbeddedPreview {
        val source = ImageIO.read(ByteArrayInputStream(jpegBytes))
        val scale = 160.0 / maxOf(source.width, source.height)
        val width = maxOf(1, (source.width * scale).toInt())
        val height = maxOf(1, (source.height * scale).toInt())
        val small = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        small.createGraphics().apply {
            setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            drawImage(source, 0, 0, width, height, null)
            dispose()
        }
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val params = writer.defaultWriteParam.apply {
            compressionMode = ImageWriteParam.MODE_EXPLICIT
            compressionQuality = 0.6f
        }
        val bytes = ByteArrayOutputStream()
        ImageIO.createImageOutputStream(bytes).use { stream ->
            writer.output = stream
            writer.write(null, IIOImage(small, null, null), params)
        }
        writer.dispose()
        return EmbeddedPreview.of(bytes.toByteArray(), width, height)
    }
}
