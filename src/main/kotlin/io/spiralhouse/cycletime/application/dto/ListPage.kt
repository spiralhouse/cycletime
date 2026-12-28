package io.spiralhouse.cycletime.application.dto

/** The most entries one answer lists. An answer that is not everything says how to get the rest. */
const val LIST_PAGE = 100

/** Which part of a list a caller asked for, from the `offset` and `limit` of an address. */
data class ListPage(val offset: Int = 0, val limit: Int = LIST_PAGE) {
    /** The offset of the following part of a list of [total], or null when this one ends it. */
    fun following(total: Int): Int? = (offset + limit).takeIf { offset < total - limit } // no sum to overflow

    companion object {
        fun of(offset: String?, limit: String?): ListPage = ListPage(
            number("offset", offset) ?: 0,
            (number("limit", limit) ?: LIST_PAGE).coerceIn(1, LIST_PAGE)
        )

        private fun number(name: String, value: String?): Int? = value?.let {
            requireNotNull(it.toIntOrNull()?.takeIf { number -> number >= 0 }) { "$name must be a whole number" }
        }
    }
}

/** How much of a long text, a description or a block reason, a list shows. */
private const val EXCERPT = 200

/** A long text as a list carries it: its start, marked when there is more. */
fun excerpt(text: String?): String? = text?.let {
    if (it.length <= EXCERPT) it
    else it.take(if (it[EXCERPT - 1].isHighSurrogate()) EXCERPT - 1 else EXCERPT) + "..."
}
