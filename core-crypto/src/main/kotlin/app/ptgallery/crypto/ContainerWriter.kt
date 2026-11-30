package app.ptgallery.crypto

import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.common.io.toHex
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** One part of one object. [partPlaintextSize] is the nominal size of every part but the last. */
class PartSpec(
    val type: ContainerType,
    val category: ContainerCategory,
    val objectId: ByteArray,
    val partIndex: Int,
    val totalPlaintextSize: Long,
    val partPlaintextSize: Long,
    val chunkSize: Int = PtgFormat.DEFAULT_CHUNK_BYTES,
) {
    init {
        require(objectId.size == PtgFormat.ID_BYTES)
        require(partPlaintextSize > 0 && partPlaintextSize % chunkSize == 0L) {
            "Part size must be a whole number of chunks"
        }
        require(totalPlaintextSize >= 0)
        require(partIndex in 0 until partCount)
    }

    val partCount: Int
        get() = if (totalPlaintextSize == 0L) {
            1
        } else {
            Math.toIntExact((totalPlaintextSize + partPlaintextSize - 1) / partPlaintextSize)
        }

    val partOffset: Long get() = partIndex * partPlaintextSize

    val partLength: Long get() = minOf(partPlaintextSize, totalPlaintextSize - partOffset)
}

data class WrittenPart(val ciphertextSize: Long, val ciphertextSha256: String, val plaintextSha256: String)

/**
 * Streams one part through AES-256-GCM using two buffers of one chunk each, whatever the
 * media size. A fresh random data key and fresh random nonces are used on every call, so
 * re-encrypting a part after a failure can never reuse a (key, nonce) pair.
 */
class ContainerWriter(private val random: RandomSource = SecureRandomSource) {

    /**
     * @param source positioned at [PartSpec.partOffset].
     * @param expectedPlaintextSha256 hash of this part's plaintext taken earlier; a mismatch
     *   means the media changed underneath us and the output must be discarded.
     */
    fun write(
        spec: PartSpec,
        vault: VaultKey,
        keySlots: List<KeySlot>,
        metadata: ByteArray,
        source: InputStream,
        sink: OutputStream,
        expectedPlaintextSha256: String? = null,
        checkpoint: () -> Unit = {},
    ): WrittenPart {
        require(metadata.size + AesGcm.TAG_BYTES <= PtgFormat.MAX_METADATA_BYTES)
        require(keySlots.size <= PtgFormat.MAX_KEY_SLOTS)

        val dataKey = random.nextBytes(AesGcm.KEY_BYTES)
        val wrappingKey = vault.dataKeyWrappingKey()
        val contentKey = ContentKeys.content(dataKey)
        val metadataKey = ContentKeys.metadata(dataKey)
        val integrityKey = ContentKeys.integrity(dataKey)
        try {
            val dataKeyNonce = random.nextBytes(AesGcm.NONCE_BYTES)
            val aad = ContainerHeader.dataKeyAad(spec.type, spec.category, vault.id, spec.objectId, spec.partIndex)
            val firstChunk = Math.toIntExact(spec.partOffset / spec.chunkSize)
            val partChunks = PtgFormat.totalChunks(spec.partLength, spec.chunkSize)
            val header = ContainerHeader(
                type = spec.type,
                category = spec.category,
                vaultId = vault.id,
                objectId = spec.objectId,
                partIndex = spec.partIndex,
                partCount = spec.partCount,
                chunkSize = spec.chunkSize,
                totalChunks = PtgFormat.totalChunks(spec.totalPlaintextSize, spec.chunkSize),
                firstChunk = firstChunk,
                partChunkCount = partChunks,
                totalPlaintextSize = spec.totalPlaintextSize,
                keySlots = keySlots,
                dataKeyNonce = dataKeyNonce,
                wrappedDataKey = AesGcm.seal(wrappingKey, dataKeyNonce, dataKey, aad),
            )
            val headerBytes = header.encode()
            val metadataNonce = random.nextBytes(AesGcm.NONCE_BYTES)
            val sealedMetadata = AesGcm.seal(metadataKey, metadataNonce, metadata, sha256(headerBytes))
            val bindingHash = SealedHeader.bindingHash(headerBytes, metadataNonce, sealedMetadata)

            val cipherDigest = MessageDigest.getInstance("SHA-256")
            val plainDigest = MessageDigest.getInstance("SHA-256")
            val counting = CountingOutputStream(DigestOutputStream(sink, cipherDigest))
            val out = DataOutputStream(counting)
            out.write(headerBytes)
            out.write(metadataNonce)
            out.writeInt(sealedMetadata.size)
            out.write(sealedMetadata)

            val integrity = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(integrityKey, "HmacSHA256")) }
            integrity.update(bindingHash)
            integrity.update(ContentKeys.intBytes(partChunks))

            val buffer = ByteArray(spec.chunkSize)
            try {
                for (offset in 0 until partChunks) {
                    checkpoint()
                    val index = firstChunk + offset
                    val length = PtgFormat.chunkLength(index, spec.totalPlaintextSize, spec.chunkSize)
                    readFully(source, buffer, length)
                    plainDigest.update(buffer, 0, length)
                    val nonce = random.nextBytes(AesGcm.NONCE_BYTES)
                    val chunkAad = ContentKeys.chunkAad(bindingHash, header, index, length)
                    val sealed = AesGcm.seal(contentKey, nonce, buffer, chunkAad, length)
                    out.writeInt(index)
                    out.writeInt(length)
                    out.write(nonce)
                    out.write(sealed)
                    integrity.update(sealed, sealed.size - AesGcm.TAG_BYTES, AesGcm.TAG_BYTES)
                }
            } finally {
                buffer.fill(0)
            }
            val plaintextSha = plainDigest.digest().toHex()
            if (expectedPlaintextSha256 != null && expectedPlaintextSha256 != plaintextSha) {
                throw AppException(AppError.MediaModified)
            }
            out.write(PtgFormat.TRAILER_MAGIC)
            out.writeInt(partChunks)
            out.write(integrity.doFinal())
            out.flush()
            return WrittenPart(counting.count, cipherDigest.digest().toHex(), plaintextSha)
        } finally {
            dataKey.fill(0)
            wrappingKey.fill(0)
            contentKey.fill(0)
            metadataKey.fill(0)
            integrityKey.fill(0)
        }
    }

    private fun readFully(source: InputStream, buffer: ByteArray, length: Int) {
        var read = 0
        while (read < length) {
            val count = source.read(buffer, read, length - read)
            // The source ended early: it was truncated or replaced after it was measured.
            if (count < 0) throw AppException(AppError.MediaModified)
            read += count
        }
    }

    private class CountingOutputStream(private val delegate: OutputStream) : OutputStream() {
        var count = 0L
            private set

        override fun write(b: Int) {
            delegate.write(b)
            count++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            delegate.write(b, off, len)
            count += len
        }

        override fun flush() = delegate.flush()
    }
}

internal object ContentKeys {
    fun content(dataKey: ByteArray) = Hkdf.derive(dataKey, "ptg/v1/content")
    fun metadata(dataKey: ByteArray) = Hkdf.derive(dataKey, "ptg/v1/metadata")
    fun integrity(dataKey: ByteArray) = Hkdf.derive(dataKey, "ptg/v1/integrity")

    fun intBytes(value: Int): ByteArray = java.nio.ByteBuffer.allocate(4).putInt(value).array()

    /**
     * label, version, binding hash, object id, category, part index, chunk index, total chunks,
     * plaintext length and a final-chunk flag. The binding hash already covers the header;
     * the explicit fields keep the binding obvious and auditable.
     */
    fun chunkAad(bindingHash: ByteArray, header: ContainerHeader, chunkIndex: Int, length: Int): ByteArray =
        java.nio.ByteBuffer.allocate(4 + 2 + 32 + PtgFormat.ID_BYTES + 1 + 4 * 4 + 1)
            .put(PtgFormat.CHUNK_AAD_LABEL)
            .putShort(PtgFormat.VERSION.toShort())
            .put(bindingHash)
            .put(header.objectId)
            .put(header.category.id.toByte())
            .putInt(header.partIndex)
            .putInt(chunkIndex)
            .putInt(header.totalChunks)
            .putInt(length)
            .put(if (chunkIndex == header.totalChunks - 1) 1 else 0)
            .array()
}
