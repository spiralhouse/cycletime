package io.spiralhouse.cycletime.accounts

/** Settings of a team server. Built once at startup; a missing setting stops the server. */
data class TeamModeConfig(
    val baseUrl: String,
    val sessionSecret: String,
    val githubClientId: String,
    val githubClientSecret: String,
    val clientMetadataHosts: Set<String> = emptySet(),
    /** Set behind a reverse proxy, so rate limits see the caller's address and not the proxy's. */
    val trustProxy: Boolean = false,
    /** GitHub logins that may create teams; `*` for anyone. Empty: only the server's first team. */
    val teamCreators: Set<String> = emptySet(),
    /** Lets the operator read /metrics; without it nobody can. */
    val metricsToken: String? = null,
    /** Bound to more than this machine's loopback address, as it is unless HOST says otherwise. */
    val listensPublicly: Boolean = false,
    /** Requests of signed-in callers worked on at once; further ones wait their turn. */
    val concurrentRequests: Int = DEFAULT_CONCURRENT_REQUESTS
) {
    /** The canonical URL of the MCP endpoint, which every agent token is issued for. */
    val mcpResource: String get() = "$baseUrl/mcp"
    val secureCookies: Boolean get() = baseUrl.startsWith("https://")

    /** What the operator should hear about at start. [openFileLimit] is null when it cannot be read. */
    fun startWarnings(openFileLimit: Long?): List<String> = listOfNotNull(
        // This server speaks plain HTTP, so an https address means something in front of it.
        ("CYCLETIME_TRUST_PROXY is not true. Run a team server behind a reverse proxy that ends TLS and " +
            "limits connections, keep it unreachable around the proxy, and set CYCLETIME_TRUST_PROXY=true; " +
            "without a proxy a stranger can stop the server with idle connections.")
                .takeIf { !trustProxy && (listensPublicly || secureCookies) },
        ("Only $openFileLimit files may be open at once; idle connections can use them up. Raise the limit " +
            "to $MIN_OPEN_FILES or more.")
                .takeIf { openFileLimit != null && openFileLimit < MIN_OPEN_FILES }
    )

    override fun toString() = "TeamModeConfig(baseUrl=$baseUrl)"

    companion object {
        const val DEFAULT_CONCURRENT_REQUESTS = 8
        private const val MIN_SECRET = 32
        private const val MIN_OPEN_FILES = 4096
        private val LOOPBACK_BINDS = setOf("127.0.0.1", "localhost", "::1")
        private val LOOPBACK = Regex("http://(localhost|127\\.0\\.0\\.1|\\[::1])(:\\d+)?")
        private val HTTPS = Regex("https://[^/?#@\\s]+")

        fun fromEnvironment(env: (String) -> String?): TeamModeConfig {
            val problems = mutableListOf<String>()
            fun required(name: String): String =
                env(name)?.takeIf { it.isNotBlank() } ?: "".also { problems += "$name is not set" }

            val baseUrl = required("CYCLETIME_BASE_URL").trim().trimEnd('/').lowercase()
            val secret = required("SESSION_SECRET")
            val clientId = required("GITHUB_CLIENT_ID")
            val clientSecret = required("GITHUB_CLIENT_SECRET")
            if (baseUrl.isNotEmpty() && !HTTPS.matches(baseUrl) && !LOOPBACK.matches(baseUrl)) {
                problems += "CYCLETIME_BASE_URL must be an https:// origin without a path (http is only for localhost)"
            }
            if (secret.isNotEmpty() && secret.length < MIN_SECRET) {
                problems += "SESSION_SECRET must be at least $MIN_SECRET characters"
            }
            val metricsToken = env("CYCLETIME_METRICS_TOKEN")?.takeIf { it.isNotBlank() }
            if (metricsToken != null && metricsToken.length < MIN_SECRET) {
                problems += "CYCLETIME_METRICS_TOKEN must be at least $MIN_SECRET characters"
            }
            val concurrent = env("CYCLETIME_CONCURRENT_REQUESTS")?.takeIf { it.isNotBlank() }
                ?.let { it.trim().toIntOrNull() ?: 0 } ?: DEFAULT_CONCURRENT_REQUESTS
            if (concurrent < 2) problems += "CYCLETIME_CONCURRENT_REQUESTS must be a number, 2 or more"
            require(problems.isEmpty()) { "Team mode cannot start: ${problems.joinToString("; ")}" }
            val hosts = env("CYCLETIME_OAUTH_CLIENT_HOSTS").orEmpty().split(',')
                .map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
            val creators = env("CYCLETIME_TEAM_CREATORS").orEmpty().split(',')
                .map { it.trim().removePrefix("@").lowercase() }.filter { it.isNotEmpty() }.toSet()
            return TeamModeConfig(
                baseUrl, secret, clientId, clientSecret, hosts,
                trustProxy = env("CYCLETIME_TRUST_PROXY")?.trim()?.lowercase() == "true",
                teamCreators = creators,
                metricsToken = metricsToken,
                listensPublicly = env("HOST")?.trim()?.takeIf { it.isNotEmpty() } !in LOOPBACK_BINDS,
                concurrentRequests = concurrent
            )
        }
    }
}
