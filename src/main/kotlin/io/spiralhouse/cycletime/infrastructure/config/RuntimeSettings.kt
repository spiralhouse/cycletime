package io.spiralhouse.cycletime.infrastructure.config

/** The port a local server tries first; it takes a free one if this is in use. */
const val PREFERRED_PORT = 47821
private const val TEAM_PORT = 8080
private const val DAEMON_IDLE_MINUTES = 60L

private val LOOPBACK_NAMES = setOf("localhost", "127.0.0.1", "[::1]")
private val LOOPBACK_BINDS = setOf("127.0.0.1", "localhost", "::1")

/** How this process is configured, read once from the environment. */
data class RuntimeSettings(
    val mode: RunMode,
    val home: DataHome,
    val bindHost: String,
    /** Null when nobody chose one, so another free port may be used instead. */
    val port: Int?,
    /** Stop after this many minutes without requests; 0 means never. */
    val idleMinutes: Long,
    /** An explicit database location, or null for the one in the data home. */
    val databaseUrl: String?,
    val extraHosts: Set<String>,
    val warnings: List<String> = emptyList()
) {
    val defaultPort: Int get() = if (mode == RunMode.TEAM) TEAM_PORT else PREFERRED_PORT

    /** Host names a request may use, or null when any is acceptable. */
    fun allowedHosts(): Set<String>? = when {
        mode == RunMode.LOCAL -> LOOPBACK_NAMES + extraHosts
        extraHosts.isEmpty() -> null
        else -> LOOPBACK_NAMES + extraHosts
    }

    fun jdbcUrl(): String = databaseUrl ?: fileDatabaseUrl(home)

    companion object {
        fun fileDatabaseUrl(home: DataHome): String {
            val path = home.database.toString().removeSuffix(".mv.db")
            require(';' !in path) { "CycleTime's data folder must not contain ';': $path" }
            // WRITE_DELAY=0: a commit reaches the file before the caller hears that it succeeded.
            return "jdbc:h2:file:$path;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;" +
                "WRITE_DELAY=0;LOCK_TIMEOUT=5000;DB_CLOSE_ON_EXIT=FALSE"
        }

        fun fromEnvironment(
            env: Map<String, String> = System.getenv(),
            daemon: Boolean = false,
            home: DataHome = DataHome.resolve(env)
        ): RuntimeSettings {
            fun value(name: String) = env[name]?.trim()?.takeIf { it.isNotEmpty() }
            fun number(name: String): Long? = value(name)?.let {
                requireNotNull(it.toLongOrNull()?.takeIf { n -> n >= 0 }) { "$name must be a number, not '$it'" }
            }

            val mode = RunMode.parse(value("CYCLETIME_MODE"))
            val team = mode == RunMode.TEAM
            val warnings = mutableListOf<String>()

            // Loopback unless somebody says otherwise; the container image sets HOST=0.0.0.0.
            val bind = value("HOST") ?: if (team) "0.0.0.0" else "127.0.0.1"
            if (!team && bind !in LOOPBACK_BINDS) {
                warnings += "HOST=$bind: the server can be reached from outside this machine. " +
                    "In a container, publish the port on 127.0.0.1 only."
            }

            // PORT is a common variable in developers' shells, so only a team server obeys it.
            val port = (number("CYCLETIME_PORT") ?: if (team) number("PORT") else null)?.toInt()

            // A local server must not open whatever database a project's shell points at.
            var database = System.getProperty("DATABASE_URL") ?: value("DATABASE_URL")
            if (!team && database != null && !database.startsWith("jdbc:h2:")) {
                warnings += "Ignoring DATABASE_URL: it is not an H2 database address."
                database = null
            }

            return RuntimeSettings(
                mode = mode,
                home = home,
                bindHost = bind,
                port = port,
                idleMinutes = number("CYCLETIME_IDLE_MINUTES") ?: if (daemon) DAEMON_IDLE_MINUTES else 0,
                databaseUrl = database,
                extraHosts = value("CYCLETIME_ALLOWED_HOSTS")
                    ?.split(",")?.map { it.trim().lowercase() }?.filter { it.isNotEmpty() }?.toSet()
                    .orEmpty(),
                warnings = warnings
            )
        }
    }
}
