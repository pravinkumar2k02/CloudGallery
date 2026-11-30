package app.ptgallery.common.backup

/**
 * Splits one media object into independently uploadable parts made of whole chunks.
 * The limit comes from the Telegram client at run time; nothing here assumes a value.
 */
object PartPlanner {
    /** Smaller parts mean less to resend after an interruption. */
    const val PREFERRED_PART_BYTES: Long = 256L * 1024 * 1024

    /** Upper bound for container header + metadata + trailer of one part. */
    const val CONTAINER_RESERVE_BYTES: Long = 2L * 1024 * 1024

    /** chunk index, length, nonce and tag. */
    const val CHUNK_OVERHEAD_BYTES: Long = 4 + 4 + 12 + 16

    fun partPlaintextSize(chunkSize: Int, uploadLimitBytes: Long, preferred: Long = PREFERRED_PART_BYTES): Long {
        require(chunkSize > 0)
        val usable = uploadLimitBytes - CONTAINER_RESERVE_BYTES
        val maxChunksByLimit = usable / (chunkSize + CHUNK_OVERHEAD_BYTES)
        require(maxChunksByLimit >= 1) { "Upload limit is smaller than one chunk" }
        val preferredChunks = (preferred / chunkSize).coerceAtLeast(1)
        return minOf(maxChunksByLimit, preferredChunks) * chunkSize
    }

    fun partCount(plaintextSize: Long, partPlaintextSize: Long): Int {
        require(plaintextSize >= 0 && partPlaintextSize > 0)
        if (plaintextSize == 0L) return 1
        return Math.toIntExact((plaintextSize + partPlaintextSize - 1) / partPlaintextSize)
    }

    fun partLength(plaintextSize: Long, partPlaintextSize: Long, partIndex: Int): Long {
        val start = partPlaintextSize * partIndex
        require(partIndex >= 0 && partIndex < partCount(plaintextSize, partPlaintextSize))
        return minOf(partPlaintextSize, plaintextSize - start)
    }
}
