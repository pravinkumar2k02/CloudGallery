package app.ptgallery.crypto

/**
 * A random 160-bit key written in Crockford base32 (no I, L, O or U) with a 20-bit checksum
 * so typing mistakes are reported as such rather than as a wrong key.
 */
object RecoveryKey {
    const val KEY_BYTES = 20
    const val GROUP_SIZE = 4
    private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    private const val DATA_CHARS = 32
    private const val CHECK_CHARS = 4

    fun generate(random: RandomSource = SecureRandomSource): ByteArray = random.nextBytes(KEY_BYTES)

    fun format(key: ByteArray): String = groups(key).joinToString("-")

    fun groups(key: ByteArray): List<String> {
        require(key.size == KEY_BYTES)
        return (encode(key, DATA_CHARS) + checksum(key)).chunked(GROUP_SIZE)
    }

    fun normalize(input: String): String = input.uppercase()
        .filter { it.isLetterOrDigit() }
        .replace('O', '0')
        .replace('I', '1')
        .replace('L', '1')

    /** Returns null when the text is not a well-formed key with a matching checksum. */
    fun parse(input: String): ByteArray? {
        val text = normalize(input)
        if (text.length != DATA_CHARS + CHECK_CHARS) return null
        val values = text.map { ALPHABET.indexOf(it) }
        if (values.any { it < 0 }) return null
        val key = ByteArray(KEY_BYTES)
        var buffer = 0
        var bits = 0
        var index = 0
        for (i in 0 until DATA_CHARS) {
            buffer = (buffer shl 5) or values[i]
            bits += 5
            if (bits >= 8) {
                bits -= 8
                key[index++] = (buffer shr bits).toByte()
                buffer = buffer and ((1 shl bits) - 1)
            }
        }
        return if (checksum(key) == text.substring(DATA_CHARS)) key else null
    }

    private fun checksum(key: ByteArray): String =
        encode(sha256("ptg-recovery-key-v1".toByteArray(Charsets.US_ASCII), key), CHECK_CHARS)

    private fun encode(bytes: ByteArray, chars: Int): String {
        val out = StringBuilder(chars)
        var buffer = 0
        var bits = 0
        var index = 0
        while (out.length < chars) {
            if (bits < 5) {
                buffer = (buffer shl 8) or (bytes[index++].toInt() and 0xFF)
                bits += 8
            }
            bits -= 5
            out.append(ALPHABET[(buffer shr bits) and 31])
            buffer = buffer and ((1 shl bits) - 1)
        }
        return out.toString()
    }
}
