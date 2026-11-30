package app.ptgallery.common.io

import java.io.File
import java.io.InputStream
import java.security.MessageDigest

fun ByteArray.toHex(): String {
    val digits = "0123456789abcdef"
    val out = CharArray(size * 2)
    forEachIndexed { i, b ->
        val v = b.toInt() and 0xFF
        out[i * 2] = digits[v ushr 4]
        out[i * 2 + 1] = digits[v and 0x0F]
    }
    return String(out)
}

fun String.hexToBytes(): ByteArray {
    require(length % 2 == 0) { "Odd hex length" }
    return ByteArray(length / 2) { i ->
        val high = Character.digit(this[i * 2], 16)
        val low = Character.digit(this[i * 2 + 1], 16)
        require(high >= 0 && low >= 0) { "Invalid hex" }
        ((high shl 4) or low).toByte()
    }
}

data class StreamFingerprint(
    val sizeBytes: Long,
    val sha256: String,
    /** SHA-256 of each consecutive [segmentSize] slice; lets each upload part be checked alone. */
    val segmentSha256: List<String>,
)

object Hashing {
    private const val BUFFER_BYTES = 128 * 1024

    fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

    fun sha256Hex(file: File, checkpoint: () -> Unit = {}): String =
        file.inputStream().use { fingerprint(it, Long.MAX_VALUE, checkpoint).sha256 }

    /** Constant-memory hashing. [checkpoint] may throw (for example on coroutine cancellation). */
    fun fingerprint(input: InputStream, segmentSize: Long, checkpoint: () -> Unit = {}): StreamFingerprint {
        require(segmentSize > 0)
        val whole = MessageDigest.getInstance("SHA-256")
        val segment = MessageDigest.getInstance("SHA-256")
        val segments = ArrayList<String>()
        val buffer = ByteArray(BUFFER_BYTES)
        var total = 0L
        var inSegment = 0L
        while (true) {
            checkpoint()
            val room = minOf(buffer.size.toLong(), segmentSize - inSegment).toInt()
            val read = input.read(buffer, 0, room)
            if (read < 0) break
            whole.update(buffer, 0, read)
            segment.update(buffer, 0, read)
            total += read
            inSegment += read
            if (inSegment == segmentSize) {
                segments += segment.digest().toHex()
                inSegment = 0
            }
        }
        if (inSegment > 0 || segments.isEmpty()) segments += segment.digest().toHex()
        return StreamFingerprint(total, whole.digest().toHex(), segments)
    }
}
