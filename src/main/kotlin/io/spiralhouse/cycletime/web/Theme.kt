package io.spiralhouse.cycletime.web

/** How pages look. [SYSTEM] follows the browser. */
enum class Theme {
    SYSTEM, LIGHT, DARK;

    val value: String get() = name.lowercase()

    companion object {
        fun parse(value: String?): Theme? = entries.firstOrNull { it.value == value }
    }
}
