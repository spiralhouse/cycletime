package io.spiralhouse.cycletime.application.services

/** The prefix of a project's issue keys, such as ACME in ACME-12. */
object ProjectKeys {
    private val VALID = Regex("^[A-Z][A-Z0-9]{1,9}$")
    private const val WORD_LENGTH = 4
    private const val MAX_INITIALS = 5

    fun isValid(key: String): Boolean = VALID.matches(key)

    /** Initials of a multi-word name, else its first letters; numbered if already [taken]. */
    fun derive(name: String, taken: Set<String>): String {
        val words = name.uppercase().split(Regex("[^A-Z0-9]+")).filter { it.isNotEmpty() }
        val raw = if (words.size > 1) {
            words.take(MAX_INITIALS).joinToString("") { it.take(1) }
        } else {
            words.firstOrNull().orEmpty().take(WORD_LENGTH)
        }
        val base = raw.dropWhile { !it.isLetter() }.takeIf { isValid(it) } ?: "PRJ"
        return (sequenceOf(base) + generateSequence(2) { it + 1 }.map { "$base$it" }).first { it !in taken }
    }
}
