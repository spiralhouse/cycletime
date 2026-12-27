package io.spiralhouse.cycletime.accounts.web

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.accept
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.URLBuilder
import io.ktor.http.isSuccess
import io.ktor.http.parameters
import io.spiralhouse.cycletime.infrastructure.auth.AuthenticationException
import io.spiralhouse.cycletime.infrastructure.auth.GitHubUser
import io.spiralhouse.cycletime.infrastructure.config.OAuthConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Who GitHub says is signing in. Production uses [GitHubOAuthIdentity]; there is no other in main code. */
interface GitHubIdentity {
    fun authorizeUrl(state: String): String
    suspend fun identify(code: String): GitHubUser
}

class GitHubOAuthIdentity(
    private val config: OAuthConfig,
    private val client: HttpClient = HttpClient(CIO)
) : GitHubIdentity {
    private val json = Json { ignoreUnknownKeys = true }

    override fun authorizeUrl(state: String): String = URLBuilder(config.authorizeUrl).apply {
        parameters.append("client_id", config.clientId)
        parameters.append("redirect_uri", config.callbackUrl)
        parameters.append("scope", "read:user")
        parameters.append("state", state)
    }.buildString()

    override suspend fun identify(code: String): GitHubUser {
        val tokenResponse = client.submitForm(
            url = config.accessTokenUrl,
            formParameters = parameters {
                append("client_id", config.clientId)
                append("client_secret", config.clientSecret)
                append("code", code)
                append("redirect_uri", config.callbackUrl)
            }
        ) { accept(ContentType.Application.Json) }
        val token = runCatching {
            json.parseToJsonElement(tokenResponse.bodyAsText()).jsonObject["access_token"]?.jsonPrimitive?.content
        }.getOrNull() ?: throw AuthenticationException("GitHub did not accept the sign-in code")

        val profile = client.get(config.userInfoUrl) {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(HttpHeaders.UserAgent, "CycleTime")
            accept(ContentType.Application.Json)
        }
        if (!profile.status.isSuccess()) throw AuthenticationException("GitHub did not return a user profile")
        return json.decodeFromString(GitHubUser.serializer(), profile.bodyAsText())
    }
}
