package app.ptgallery.crypto

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters

data class Argon2Settings(val memoryKiB: Int, val iterations: Int, val parallelism: Int = 1)

/**
 * Accepted parameter range. The floor follows the OWASP minimum for Argon2id (19 MiB, t=2).
 * The ceiling stops a tampered header from forcing an out-of-memory or hour-long derivation.
 */
object KdfLimits {
    const val MIN_MEMORY_KIB = 19 * 1024
    const val MAX_MEMORY_KIB = 256 * 1024
    const val MIN_ITERATIONS = 2
    const val MAX_ITERATIONS = 24
    const val MAX_PARALLELISM = 4
    const val SALT_BYTES = 16

    fun isAcceptable(settings: Argon2Settings): Boolean =
        settings.memoryKiB in MIN_MEMORY_KIB..MAX_MEMORY_KIB &&
            settings.iterations in MIN_ITERATIONS..MAX_ITERATIONS &&
            settings.parallelism in 1..MAX_PARALLELISM
}

fun interface PasswordKdf {
    fun derive(password: ByteArray, salt: ByteArray, settings: Argon2Settings): ByteArray
}

/** Argon2id version 1.3 from Bouncy Castle (pure Java, so identical on every ABI and in tests). */
object Argon2id : PasswordKdf {
    override fun derive(password: ByteArray, salt: ByteArray, settings: Argon2Settings): ByteArray {
        val parameters = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withSalt(salt)
            .withMemoryAsKB(settings.memoryKiB)
            .withIterations(settings.iterations)
            .withParallelism(settings.parallelism)
            .build()
        val generator = Argon2BytesGenerator().apply { init(parameters) }
        return ByteArray(AesGcm.KEY_BYTES).also { generator.generateBytes(password, it) }
    }
}

data class KdfCalibration(val settings: Argon2Settings, val measuredMs: Long)

/** Picks parameters that cost roughly 250-750 ms on this device, never below the floor. */
object KdfCalibrator {
    const val MIN_TARGET_MS = 250L
    const val IDEAL_MS = 400L
    const val MAX_TARGET_MS = 750L
    private const val PREFERRED_MEMORY_KIB = 46 * 1024

    /** @param availableHeapBytes memory the runtime can still allocate; Bouncy Castle uses the Java heap. */
    fun calibrate(availableHeapBytes: Long, measure: (Argon2Settings) -> Long): KdfCalibration {
        var memory = if (availableHeapBytes >= PREFERRED_MEMORY_KIB * 1024L * 2) {
            PREFERRED_MEMORY_KIB
        } else {
            KdfLimits.MIN_MEMORY_KIB
        }
        var settings = Argon2Settings(memory, KdfLimits.MIN_ITERATIONS)
        var elapsed = measure(settings)
        if (elapsed > MAX_TARGET_MS && memory > KdfLimits.MIN_MEMORY_KIB) {
            memory = KdfLimits.MIN_MEMORY_KIB
            settings = Argon2Settings(memory, KdfLimits.MIN_ITERATIONS)
            elapsed = measure(settings)
        }
        if (elapsed >= MIN_TARGET_MS) return KdfCalibration(settings, elapsed)

        val perIteration = (elapsed.coerceAtLeast(1)).toDouble() / settings.iterations
        var iterations = Math.ceil(IDEAL_MS / perIteration).toInt()
            .coerceIn(KdfLimits.MIN_ITERATIONS, KdfLimits.MAX_ITERATIONS)
        settings = Argon2Settings(memory, iterations)
        elapsed = measure(settings)
        // Correct for a non-linear estimate (JIT warm-up usually makes later runs faster).
        while (elapsed < MIN_TARGET_MS && iterations < KdfLimits.MAX_ITERATIONS) {
            settings = Argon2Settings(memory, ++iterations)
            elapsed = measure(settings)
        }
        while (elapsed > MAX_TARGET_MS && iterations > KdfLimits.MIN_ITERATIONS) {
            settings = Argon2Settings(memory, --iterations)
            elapsed = measure(settings)
        }
        return KdfCalibration(settings, elapsed)
    }
}
