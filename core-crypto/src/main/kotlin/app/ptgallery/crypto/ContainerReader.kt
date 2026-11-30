package app.ptgallery.crypto

import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import app.ptgallery.common.io.toHex
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import javax.crypto.AEADBadTagException
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** What the caller expects to be reading; guards against a different valid part being substituted. */
class ExpectedPart(val objectId: ByteArray, val partIndex: Int, val type: ContainerType)

class DecryptedPart(val header: ContainerHeader, val metadata: ByteArray, val plaintextBytes: Long)

object ContainerReader {

    fun openMetadata(sealed: SealedHeader, vault: VaultKey): ByteArray = withDataKey(sealed.header, vault) { dataKey ->
        val key = ContentKeys.metadata(dataKey)
        try {
            authenticated { AesGcm.open(key, sealed.metadataNonce, sealed.metadataCiphertext, sealed.metadataAad()) }
        } finally {
            key.fill(0)
        }
    }

    /**
     * Decrypts a complete part. A chunk reaches [sink] only after its tag verified, but the
     * part as a whole is trustworthy only when this returns: on any exception the caller must
     * discard everything written to [sink]. [ObjectDecryptor] does exactly that.
     */
    fun decrypt(
        input: InputStream,
        vault: VaultKey,
        sink: OutputStream,
        expected: ExpectedPart? = null,
        checkpoint: () -> Unit = {},
    ): DecryptedPart {
        val sealed = SealedHeader.read(input)
        val header = sealed.header
        if (expected != null &&
            (!header.objectId.contentEquals(expected.objectId) ||
                header.partIndex != expected.partIndex || header.type != expected.type)
        ) {
            throw AppException(AppError.CorruptedData)
        }
        val metadata = openMetadata(sealed, vault)
        return withDataKey(header, vault) { dataKey ->
            val contentKey = ContentKeys.content(dataKey)
            val integrityKey = ContentKeys.integrity(dataKey)
            try {
                val bindingHash = sealed.bindingHash()
                val integrity = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(integrityKey, "HmacSHA256")) }
                integrity.update(bindingHash)
                integrity.update(ContentKeys.intBytes(header.partChunkCount))
                val data = DataInputStream(input)
                var written = 0L
                try {
                    for (offset in 0 until header.partChunkCount) {
                        checkpoint()
                        val index = header.firstChunk + offset
                        val storedIndex = data.readInt()
                        val length = data.readInt()
                        // Order and length are fully determined by the header.
                        if (storedIndex != index) throw AppException(AppError.CorruptedData)
                        if (length != PtgFormat.chunkLength(index, header.totalPlaintextSize, header.chunkSize)) {
                            throw AppException(AppError.CorruptedData)
                        }
                        val nonce = data.readExactly(AesGcm.NONCE_BYTES)
                        val ciphertext = data.readExactly(length + AesGcm.TAG_BYTES)
                        val aad = ContentKeys.chunkAad(bindingHash, header, index, length)
                        val plain = authenticated { AesGcm.open(contentKey, nonce, ciphertext, aad) }
                        integrity.update(ciphertext, length, AesGcm.TAG_BYTES)
                        sink.write(plain)
                        written += plain.size
                        plain.fill(0)
                    }
                    val trailer = data.readExactly(PtgFormat.TRAILER_MAGIC.size)
                    val count = data.readInt()
                    val storedMac = data.readExactly(32)
                    if (!trailer.contentEquals(PtgFormat.TRAILER_MAGIC) || count != header.partChunkCount ||
                        !MessageDigest.isEqual(storedMac, integrity.doFinal())
                    ) {
                        throw AppException(AppError.CorruptedData)
                    }
                    if (data.read() != -1) throw AppException(AppError.CorruptedData)
                } catch (e: EOFException) {
                    throw AppException(AppError.MissingChunk, e)
                }
                sink.flush()
                DecryptedPart(header, metadata, written)
            } finally {
                contentKey.fill(0)
                integrityKey.fill(0)
            }
        }
    }

    private inline fun <T> withDataKey(header: ContainerHeader, vault: VaultKey, block: (ByteArray) -> T): T {
        if (!header.vaultId.contentEquals(vault.id)) throw AppException(AppError.WrongRecoverySecret)
        val wrappingKey = vault.dataKeyWrappingKey()
        val dataKey = try {
            authenticated { AesGcm.open(wrappingKey, header.dataKeyNonce, header.wrappedDataKey, header.dataKeyAad()) }
        } finally {
            wrappingKey.fill(0)
        }
        try {
            return block(dataKey)
        } finally {
            dataKey.fill(0)
        }
    }

    private inline fun <T> authenticated(block: () -> T): T = try {
        block()
    } catch (e: AEADBadTagException) {
        throw AppException(AppError.CorruptedData, e)
    }
}

/** Reassembles a multi-part object into a private file, all or nothing. */
object ObjectDecryptor {
    private const val PARTIAL_SUFFIX = ".partial"

    /**
     * [target] appears (by atomic rename) only after every part, every chunk, the total length
     * and the whole-file SHA-256 verified. Any failure or cancellation removes all plaintext.
     */
    fun decryptToFile(
        parts: List<File>,
        vault: VaultKey,
        objectId: ByteArray,
        expectedSize: Long,
        expectedSha256: String,
        target: File,
        checkpoint: () -> Unit = {},
    ) {
        if (parts.isEmpty()) throw AppException(AppError.MissingChunk)
        val partial = File(target.parentFile, target.name + PARTIAL_SUFFIX)
        var published = false
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            var nextChunk = 0
            var totalChunks = -1
            partial.outputStream().use { file ->
                val sink = java.security.DigestOutputStream(file, digest)
                parts.forEachIndexed { index, part ->
                    if (!part.isFile) throw AppException(AppError.MissingChunk)
                    val result = part.inputStream().buffered().use {
                        ContainerReader.decrypt(
                            it, vault, sink, ExpectedPart(objectId, index, ContainerType.MEDIA_PART), checkpoint,
                        )
                    }
                    val header = result.header
                    if (header.partCount != parts.size) throw AppException(AppError.MissingChunk)
                    if (header.firstChunk != nextChunk || header.totalPlaintextSize != expectedSize ||
                        (totalChunks != -1 && header.totalChunks != totalChunks)
                    ) {
                        throw AppException(AppError.CorruptedData)
                    }
                    totalChunks = header.totalChunks
                    nextChunk += header.partChunkCount
                    total += result.plaintextBytes
                }
                sink.flush()
                file.fd.sync()
            }
            if (nextChunk != totalChunks) throw AppException(AppError.MissingChunk)
            if (total != expectedSize || digest.digest().toHex() != expectedSha256) {
                throw AppException(AppError.CorruptedData)
            }
            Files.move(partial.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            published = true
        } finally {
            if (!published) partial.delete()
        }
    }

    /** Removes plaintext left behind if the process was killed during decryption. */
    fun deleteStalePartials(directory: File): Int =
        directory.walkTopDown().filter { it.isFile && it.name.endsWith(PARTIAL_SUFFIX) }.count { it.delete() }
}
