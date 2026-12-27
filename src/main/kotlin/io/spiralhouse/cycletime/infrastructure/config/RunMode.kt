package io.spiralhouse.cycletime.infrastructure.config

/** `CYCLETIME_MODE`: one person on one machine, or a shared server with accounts. */
enum class RunMode {
    LOCAL,
    TEAM;

    companion object {
        fun parse(value: String?): RunMode = when (value?.trim()?.lowercase()) {
            null, "", "local" -> LOCAL
            "team" -> TEAM
            else -> throw IllegalArgumentException("CYCLETIME_MODE must be 'local' or 'team', not '$value'")
        }
    }
}
