package app.ptgallery.common.security

enum class PassphraseProblem { TOO_SHORT, TOO_COMMON, TOO_REPETITIVE, TOO_SIMPLE }

data class PassphraseAssessment(val problems: List<PassphraseProblem>, val score: Int) {
    val acceptable: Boolean get() = problems.isEmpty()
}

/**
 * Minimum bar for a secret whose offline brute-force is protected only by Argon2id:
 * anyone holding the ciphertext can try guesses.
 */
object PassphraseStrength {
    const val MIN_LENGTH = 12

    private val commonFragments = listOf(
        "password", "passphrase", "qwerty", "123456", "letmein", "iloveyou", "welcome",
        "admin", "abc123", "111111", "000000", "telegram", "gallery", "backup",
    )

    fun assess(passphrase: CharSequence): PassphraseAssessment {
        val text = passphrase.toString()
        val problems = ArrayList<PassphraseProblem>()
        if (text.length < MIN_LENGTH) problems += PassphraseProblem.TOO_SHORT

        val lower = text.lowercase()
        // A common word is a problem only when little else surrounds it.
        if (commonFragments.any { it in lower && lower.replace(it, "").length < 8 }) {
            problems += PassphraseProblem.TOO_COMMON
        }
        if (text.isNotEmpty() && text.toSet().size < 6) problems += PassphraseProblem.TOO_REPETITIVE

        val classes = listOf(
            text.any(Char::isLowerCase),
            text.any(Char::isUpperCase),
            text.any(Char::isDigit),
            text.any { !it.isLetterOrDigit() },
        ).count { it }
        val words = text.trim().split(Regex("[\\s_.-]+")).count { it.length >= 3 }
        // Either mix character types, or use a long multi-word phrase.
        if (classes < 3 && !(words >= 4 && text.length >= 16) && !(classes >= 2 && text.length >= 16)) {
            problems += PassphraseProblem.TOO_SIMPLE
        }

        val score = (classes + (text.length / 8).coerceAtMost(3) - problems.size).coerceIn(0, 4)
        return PassphraseAssessment(problems.distinct(), if (problems.isEmpty()) score.coerceAtLeast(2) else score.coerceAtMost(1))
    }
}
