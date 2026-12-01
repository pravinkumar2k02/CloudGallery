package app.ptgallery.crypto

import app.ptgallery.common.error.AppError
import app.ptgallery.common.error.AppException
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.InputStream

enum class ContainerType(val id: Int) {
    MEDIA_PART(1),
    CATALOG(2),
}

enum class ContainerCategory(val id: Int) {
    PHOTO(1),
    VIDEO(2),
    CATALOG(3),
}

/**
 * The version 1 ".ptg" layout. All integers are big-endian. See SECURITY.md for the full
 * specification; this file is its single source of truth in code.
 *
 * ```
 * magic[4] version:u16 algorithm:u8 type:u8 headerLength:u32 header[headerLength]
 * metaNonce[12] metaLength:u32 metaCiphertext[metaLength]
 * ( chunkIndex:u32 plainLength:u32 nonce[12] ciphertext[plainLength+16] ) x partChunkCount
 * "PTGE" chunkCount:u32 integrity[32]
 * ```
 */
object PtgFormat {
    val MAGIC = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'T'.code.toByte(), 'G'.code.toByte())
    val TRAILER_MAGIC = "PTGE".toByteArray(Charsets.US_ASCII)
    val CHUNK_AAD_LABEL = "PTGC".toByteArray(Charsets.US_ASCII)
    const val VERSION = 1

    /** AES-256-GCM chunks, HKDF-SHA-256 sub-keys, HMAC-SHA-256 trailer. */
    const val ALGORITHM_AES256_GCM_CHUNKED = 1

    const val DEFAULT_CHUNK_BYTES = 1024 * 1024
    const val MIN_CHUNK_BYTES = 4 * 1024
    const val MAX_CHUNK_BYTES = 8 * 1024 * 1024
    const val MAX_HEADER_BYTES = 8 * 1024
    const val MAX_METADATA_BYTES = 1024 * 1024
    const val MAX_KEY_SLOTS = 4
    const val ID_BYTES = 16
    const val TRAILER_BYTES = 4 + 4 + 32

    fun totalChunks(plaintextSize: Long, chunkSize: Int): Int =
        if (plaintextSize == 0L) 1 else Math.toIntExact((plaintextSize + chunkSize - 1) / chunkSize)

    fun chunkLength(chunkIndex: Int, plaintextSize: Long, chunkSize: Int): Int =
        minOf(chunkSize.toLong(), plaintextSize - chunkIndex.toLong() * chunkSize).coerceAtLeast(0).toInt()
}

/** Works out how much of a container's start holds its header and encrypted metadata. */
object PtgPrefix {
    private const val FIXED = 4 + 2 + 1 + 1 + 4

    /**
     * @return the number of leading bytes [SealedHeader.read] needs, or null if [prefix] is too
     *   short to tell.
     * @throws AppException CorruptedData if [prefix] is not the start of a container.
     */
    fun requiredLength(prefix: ByteArray): Int? {
        if (prefix.size < FIXED) return null
        if (!prefix.copyOf(PtgFormat.MAGIC.size).contentEquals(PtgFormat.MAGIC)) throw AppException(AppError.CorruptedData)
        val headerLength = intAt(prefix, FIXED - 4)
        if (headerLength !in 1..PtgFormat.MAX_HEADER_BYTES) throw AppException(AppError.CorruptedData)
        val metadataLengthAt = FIXED + headerLength + AesGcm.NONCE_BYTES
        if (prefix.size < metadataLengthAt + 4) return null
        val metadataLength = intAt(prefix, metadataLengthAt)
        if (metadataLength !in AesGcm.TAG_BYTES..PtgFormat.MAX_METADATA_BYTES) throw AppException(AppError.CorruptedData)
        return metadataLengthAt + 4 + metadataLength
    }

    private fun intAt(bytes: ByteArray, offset: Int): Int =
        (0 until 4).fold(0) { value, i -> (value shl 8) or (bytes[offset + i].toInt() and 0xFF) }
}

/** The plaintext, authenticated header of one container. */
class ContainerHeader(
    val type: ContainerType,
    val category: ContainerCategory,
    val vaultId: ByteArray,
    val objectId: ByteArray,
    val partIndex: Int,
    val partCount: Int,
    val chunkSize: Int,
    val totalChunks: Int,
    val firstChunk: Int,
    val partChunkCount: Int,
    val totalPlaintextSize: Long,
    val keySlots: List<KeySlot>,
    val dataKeyNonce: ByteArray,
    val wrappedDataKey: ByteArray,
) {
    /** Preamble + header length + header body, exactly as stored. */
    fun encode(): ByteArray {
        val body = ByteArrayOutputStream()
        DataOutputStream(body).apply {
            write(vaultId)
            write(objectId)
            writeByte(category.id)
            writeInt(partIndex)
            writeInt(partCount)
            writeInt(chunkSize)
            writeInt(totalChunks)
            writeInt(firstChunk)
            writeInt(partChunkCount)
            writeLong(totalPlaintextSize)
            writeByte(keySlots.size)
            for (slot in keySlots) {
                writeByte(slot.type.id)
                writeInt(slot.kdf.memoryKiB)
                writeInt(slot.kdf.iterations)
                writeByte(slot.kdf.parallelism)
                writeByte(slot.salt.size)
                write(slot.salt)
                write(slot.nonce)
                write(slot.wrappedKey)
            }
            write(dataKeyNonce)
            write(wrappedDataKey)
        }
        val bytes = body.toByteArray()
        check(bytes.size <= PtgFormat.MAX_HEADER_BYTES)
        val out = ByteArrayOutputStream()
        DataOutputStream(out).apply {
            write(PtgFormat.MAGIC)
            writeShort(PtgFormat.VERSION)
            writeByte(PtgFormat.ALGORITHM_AES256_GCM_CHUNKED)
            writeByte(type.id)
            writeInt(bytes.size)
            write(bytes)
        }
        return out.toByteArray()
    }

    /** Authenticated data binding a wrapped data key to this exact object part. */
    fun dataKeyAad(): ByteArray = dataKeyAad(type, category, vaultId, objectId, partIndex)

    companion object {
        fun dataKeyAad(
            type: ContainerType,
            category: ContainerCategory,
            vaultId: ByteArray,
            objectId: ByteArray,
            partIndex: Int,
        ): ByteArray {
            val out = ByteArrayOutputStream()
            DataOutputStream(out).apply {
                writeBytes("PTGK")
                writeShort(PtgFormat.VERSION)
                writeByte(type.id)
                writeByte(category.id)
                write(vaultId)
                write(objectId)
                writeInt(partIndex)
            }
            return out.toByteArray()
        }
    }
}

/** Header and encrypted metadata as read from a stream, before any key is applied. */
class SealedHeader(
    val header: ContainerHeader,
    val metadataNonce: ByteArray,
    val metadataCiphertext: ByteArray,
    private val headerBytes: ByteArray,
) {
    /** Authenticated data of the metadata block: the exact header bytes. */
    fun metadataAad(): ByteArray = sha256(headerBytes)

    /** Binds every chunk to the header and the metadata block. */
    fun bindingHash(): ByteArray = bindingHash(headerBytes, metadataNonce, metadataCiphertext)

    companion object {
        fun bindingHash(headerBytes: ByteArray, nonce: ByteArray, ciphertext: ByteArray): ByteArray =
            sha256(headerBytes, nonce, intBytes(ciphertext.size), ciphertext)

        private fun intBytes(value: Int) = byteArrayOf(
            (value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte(),
        )

        /** Parses and structurally validates; authenticity is established only by decryption. */
        fun read(input: InputStream): SealedHeader {
            val data = DataInputStream(input)
            try {
                val magic = data.readExactly(PtgFormat.MAGIC.size)
                if (!magic.contentEquals(PtgFormat.MAGIC)) corrupt()
                val version = data.readUnsignedShort()
                if (version != PtgFormat.VERSION) throw AppException(AppError.UnsupportedFormat(version))
                val algorithm = data.readUnsignedByte()
                if (algorithm != PtgFormat.ALGORITHM_AES256_GCM_CHUNKED) {
                    throw AppException(AppError.UnsupportedFormat(version))
                }
                val typeId = data.readUnsignedByte()
                val type = ContainerType.entries.firstOrNull { it.id == typeId } ?: corrupt()
                val bodyLength = data.readInt()
                if (bodyLength !in 1..PtgFormat.MAX_HEADER_BYTES) corrupt()
                val body = data.readExactly(bodyLength)
                val header = parseBody(type, body)

                val metadataNonce = data.readExactly(AesGcm.NONCE_BYTES)
                val metadataLength = data.readInt()
                if (metadataLength !in AesGcm.TAG_BYTES..PtgFormat.MAX_METADATA_BYTES) corrupt()
                val metadata = data.readExactly(metadataLength)

                // The encoder is canonical, so re-encoding must reproduce the stored bytes.
                val stored = header.encode()
                val storedBody = stored.copyOfRange(stored.size - bodyLength, stored.size)
                if (!storedBody.contentEquals(body)) corrupt()
                return SealedHeader(header, metadataNonce, metadata, stored)
            } catch (e: EOFException) {
                throw AppException(AppError.CorruptedData, e)
            }
        }

        private fun parseBody(type: ContainerType, body: ByteArray): ContainerHeader {
            val data = DataInputStream(body.inputStream())
            val vaultId = data.readExactly(PtgFormat.ID_BYTES)
            val objectId = data.readExactly(PtgFormat.ID_BYTES)
            val categoryId = data.readUnsignedByte()
            val category = ContainerCategory.entries.firstOrNull { it.id == categoryId } ?: corrupt()
            val partIndex = data.readInt()
            val partCount = data.readInt()
            val chunkSize = data.readInt()
            val totalChunks = data.readInt()
            val firstChunk = data.readInt()
            val partChunkCount = data.readInt()
            val size = data.readLong()
            val slotCount = data.readUnsignedByte()
            if (slotCount > PtgFormat.MAX_KEY_SLOTS) corrupt()
            val slots = List(slotCount) {
                val slotType = SlotType.of(data.readUnsignedByte()) ?: corrupt()
                val kdf = Argon2Settings(data.readInt(), data.readInt(), data.readUnsignedByte())
                val saltLength = data.readUnsignedByte()
                if (saltLength !in 8..64) corrupt()
                KeySlot(
                    slotType,
                    kdf,
                    data.readExactly(saltLength),
                    data.readExactly(AesGcm.NONCE_BYTES),
                    data.readExactly(KeySlot.WRAPPED_BYTES),
                )
            }
            val dataKeyNonce = data.readExactly(AesGcm.NONCE_BYTES)
            val wrappedKey = data.readExactly(KeySlot.WRAPPED_BYTES)
            if (data.read() != -1) corrupt()

            val consistent = chunkSize in PtgFormat.MIN_CHUNK_BYTES..PtgFormat.MAX_CHUNK_BYTES &&
                size >= 0 &&
                size <= Int.MAX_VALUE.toLong() * chunkSize &&
                partCount >= 1 && partIndex in 0 until partCount &&
                totalChunks == PtgFormat.totalChunks(size, chunkSize) &&
                firstChunk >= 0 && partChunkCount >= 1 &&
                firstChunk.toLong() + partChunkCount <= totalChunks &&
                (partIndex != 0 || firstChunk == 0) &&
                (partIndex != partCount - 1 || firstChunk + partChunkCount == totalChunks)
            if (!consistent) corrupt()
            return ContainerHeader(
                type, category, vaultId, objectId, partIndex, partCount, chunkSize, totalChunks,
                firstChunk, partChunkCount, size, slots, dataKeyNonce, wrappedKey,
            )
        }

        private fun corrupt(): Nothing = throw AppException(AppError.CorruptedData)
    }
}

internal fun DataInputStream.readExactly(count: Int): ByteArray = ByteArray(count).also(::readFully)
