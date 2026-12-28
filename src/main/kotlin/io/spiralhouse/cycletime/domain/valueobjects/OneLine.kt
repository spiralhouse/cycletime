package io.spiralhouse.cycletime.domain.valueobjects

/**
 * Titles, names, labels and keys are one line of plain text. They are printed into the context of
 * other people's sessions, so a line break or a text-reordering character in one would let its
 * author write lines of their own there.
 */
object OneLine {
    /** How much of a very long title is printed. */
    const val SHOWN_LENGTH = 200

    /** Completes "Issue title ..." when input is refused. */
    const val RULE = "must be one line of plain text: no line breaks, control characters or text-direction overrides"

    private val FORBIDDEN_RANGES = listOf(
        0x2028..0x2029, // line and paragraph separators
        0x061C..0x061C, 0x200E..0x200F, 0x202A..0x202E, 0x2066..0x2069, // bidirectional controls
        0xE0000..0xE007F // invisible "tag" characters
    )

    private fun isForbidden(codePoint: Int): Boolean =
        Character.isISOControl(codePoint) || FORBIDDEN_RANGES.any { codePoint in it }

    fun isClean(text: String): Boolean = text.codePoints().noneMatch(::isForbidden)

    /** For imported text: every forbidden character becomes a space. */
    fun clean(text: String): String {
        if (isClean(text)) return text
        val cleaned = StringBuilder(text.length)
        text.codePoints().forEach { cleaned.appendCodePoint(if (isForbidden(it)) ' '.code else it) }
        return cleaned.toString()
    }

    /** For printing: clean, and shortened if very long. */
    fun shown(text: String): String {
        val cleaned = clean(text)
        if (cleaned.length <= SHOWN_LENGTH) return cleaned
        val end = if (cleaned[SHOWN_LENGTH - 1].isHighSurrogate()) SHOWN_LENGTH - 1 else SHOWN_LENGTH
        return cleaned.substring(0, end) + "..."
    }

    /**
     * What a person or a program calls itself, for use inside our own sentences: short, and without
     * the punctuation that could end the sentence and start another. Null if no name is left.
     */
    fun inSentence(name: String): String? {
        val words = clean(name).replace(NOT_IN_A_NAME, " ").trim()
        return when {
            words.codePoints().noneMatch(Character::isLetterOrDigit) -> null
            words.codePointCount(0, words.length) <= NAME_LENGTH -> words
            else -> words.substring(0, words.offsetByCodePoints(0, NAME_LENGTH)).trimEnd() + "..."
        }
    }

    private const val NAME_LENGTH = 40
    private val NOT_IN_A_NAME = Regex("(?:[^\\p{L}\\p{M}\\p{N}.'\u2019_-]|\\.(?![\\p{L}\\p{N}]))+")
}
