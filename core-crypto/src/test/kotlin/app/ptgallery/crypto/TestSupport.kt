package app.ptgallery.crypto

import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.common.io.Hashing
import app.ptgallery.common.io.toHex
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import kotlin.random.Random

const val CHUNK = PtgFormat.MIN_CHUNK_BYTES

fun payload(size: Int, seed: Int = 7): ByteArray = Random(seed).nextBytes(size)

class EncodedObject(
    val vault: VaultKey,
    val objectId: ByteArray,
    val plaintext: ByteArray,
    val parts: List<ByteArray>,
) {
    val sha256: String get() = Hashing.sha256Hex(plaintext)
}

fun encodeObject(
    plaintext: ByteArray,
    vault: VaultKey = VaultKey.generate(),
    chunksPerPart: Int = 2,
    objectId: ByteArray = SecureRandomSource.nextBytes(16),
    writer: ContainerWriter = ContainerWriter(),
    slots: List<KeySlot> = emptyList(),
    metadata: ByteArray = "{\"secret\":\"IMG_holiday.jpg\"}".toByteArray(),
): EncodedObject {
    val partSize = CHUNK.toLong() * chunksPerPart
    val probe = PartSpec(ContainerType.MEDIA_PART, ContainerCategory.PHOTO, objectId, 0, plaintext.size.toLong(), partSize, CHUNK)
    val parts = (0 until probe.partCount).map { index ->
        val spec = PartSpec(ContainerType.MEDIA_PART, ContainerCategory.PHOTO, objectId, index, plaintext.size.toLong(), partSize, CHUNK)
        val out = ByteArrayOutputStream()
        val source = ByteArrayInputStream(plaintext, spec.partOffset.toInt(), spec.partLength.toInt())
        writer.write(spec, vault, slots, metadata, source, out)
        out.toByteArray()
    }
    return EncodedObject(vault, objectId, plaintext, parts)
}

/** Byte ranges of the individual chunk records inside a container. */
fun chunkRecords(container: ByteArray): List<IntRange> {
    val stream = ByteArrayInputStream(container)
    val sealed = SealedHeader.read(stream)
    val data = DataInputStream(stream)
    var position = container.size - stream.available()
    return List(sealed.header.partChunkCount) {
        data.readInt()
        val length = data.readInt()
        val record = 4 + 4 + AesGcm.NONCE_BYTES + length + AesGcm.TAG_BYTES
        data.skipBytes(record - 8)
        (position until position + record).also { position += record }
    }
}

fun decryptPart(bytes: ByteArray, vault: VaultKey): ByteArray {
    val out = ByteArrayOutputStream()
    ContainerReader.decrypt(ByteArrayInputStream(bytes), vault, out)
    return out.toByteArray()
}

inline fun assertAppError(vararg allowed: AppError, block: () -> Unit) {
    try {
        block()
    } catch (e: AppException) {
        assertTrue("Unexpected error ${e.error.code}", e.error in allowed)
        return
    }
    fail("Expected one of ${allowed.joinToString { it.code }}")
}

fun ByteArray.hex() = toHex()
