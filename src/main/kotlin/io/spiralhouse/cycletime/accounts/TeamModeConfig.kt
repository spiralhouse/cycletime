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
    val metricsToken: String? = null
) {
    /** The canonical URL of the MCP endpoint, which every agent token is issued for. */
    val mcpResource: String get() = "$baseUrl/mcp"
    val secureCookies: Boolean get() = baseUrl.startsWith("https://")

    override fun toString() = "TeamModeConfig(baseUrl=$baseUrl)"

    companion object {
        private const val MIN_SECRET = 32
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
            require(problems.isEmpty()) { "Team mode cannot start: ${problems.joinToString("; ")}" }
            val hosts = env("CYCLETIME_OAUTH_CLIENT_HOSTS").orEmpty().split(',')
                .map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
            val creators = env("CYCLETIME_TEAM_CREATORS").orEmpty().split(',')
                .map { it.trim().removePrefix("@").lowercase() }.filter { it.isNotEmpty() }.toSet()
            return TeamModeConfig(
                baseUrl, secret, clientId, clientSecret, hosts,
                trustProxy = env("CYCLETIME_TRUST_PROXY")?.trim()?.lowercase() == "true",
                teamCreators = creators,
                metricsToken = metricsToken
            )
        }
    }
}
