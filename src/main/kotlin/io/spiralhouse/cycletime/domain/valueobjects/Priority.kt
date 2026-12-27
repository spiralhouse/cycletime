package io.spiralhouse.cycletime.domain.valueobjects

import kotlinx.serialization.Serializable

/**
 * How urgent an issue is. [level] is what the database stores; higher is more urgent.
 */
@Serializable
enum class Priority(val level: Int) {
    NONE(0),
    LOW(1),
    MEDIUM(2),
    HIGH(3),
    URGENT(4);

    companion object {
        fun fromLevel(level: Int): Priority = entries.firstOrNull { it.level == level } ?: NONE

        fun fromString(value: String): Priority =
            entries.firstOrNull { it.name.equals(value.trim(), ignoreCase = true) }
                ?: throw IllegalArgumentException("Invalid priority '$value'. Use urgent, high, medium, low or none")
    }
}
