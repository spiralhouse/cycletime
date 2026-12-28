package io.spiralhouse.cycletime.accounts.oauth

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.URLBuilder
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveParameters
import io.ktor.server.request.receiveText
import io.ktor.server.request.uri
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.spiralhouse.cycletime.accounts.AccountException
import io.spiralhouse.cycletime.accounts.AccountService
import io.spiralhouse.cycletime.accounts.RateLimiter
import io.spiralhouse.cycletime.accounts.TeamModeConfig
import io.spiralhouse.cycletime.accounts.web.WebAuth
import io.spiralhouse.cycletime.accounts.web.clientAddress
import io.spiralhouse.cycletime.accounts.web.handlingAccountErrors
import io.spiralhouse.cycletime.accounts.web.respondPage
import io.spiralhouse.cycletime.accounts.web.seeOther
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URI

const val PROTECTED_RESOURCE_PATH = "/.well-known/oauth-protected-resource"

/** The `WWW-Authenticate` value of a 401 from `/mcp`, which is where a client's sign-in starts. */
fun bearerChallenge(config: TeamModeConfig, invalidToken: Boolean): String {
    val error = if (invalidToken) "error=\"invalid_token\", " else ""
    return "Bearer ${error}resource_metadata=\"${config.baseUrl}$PROTECTED_RESOURCE_PATH/mcp\", " +
        "scope=\"${OAuthService.SCOPE}\""
}

private const val MAX_REGISTRATION = 16_384
private val CHALLENGE = Regex("[A-Za-z0-9_-]{43}")

private fun strings(vararg values: String) = buildJsonArray { values.forEach { add(it) } }

private suspend fun ApplicationCall.respondJson(
    status: HttpStatusCode = HttpStatusCode.OK,
    body: JsonObjectBuilder.() -> Unit
) {
    response.header(HttpHeaders.CacheControl, "no-store")
    respondText(buildJsonObject(body).toString(), ContentType.Application.Json, status)
}

private suspend fun ApplicationCall.respondOAuthError(
    error: String,
    description: String,
    status: HttpStatusCode = HttpStatusCode.BadRequest
) = respondJson(status) {
    put("error", error)
    put("error_description", description)
}

private fun Route.metadataRoutes(config: TeamModeConfig) {
    listOf(PROTECTED_RESOURCE_PATH, "$PROTECTED_RESOURCE_PATH/mcp").forEach { path ->
        get(path) {
            call.respondJson {
                put("resource", config.mcpResource)
                put("authorization_servers", strings(config.baseUrl))
                put("bearer_methods_supported", strings("header"))
                put("scopes_supported", strings(OAuthService.SCOPE))
                put("resource_name", "CycleTime")
            }
        }
    }

    get("/.well-known/oauth-authorization-server") {
        call.respondJson {
            put("issuer", config.baseUrl)
            put("authorization_endpoint", "${config.baseUrl}/oauth/authorize")
            put("token_endpoint", "${config.baseUrl}/oauth/token")
            put("registration_endpoint", "${config.baseUrl}/oauth/register")
            put("revocation_endpoint", "${config.baseUrl}/oauth/revoke")
            put("response_types_supported", strings("code"))
            put("grant_types_supported", strings("authorization_code", "refresh_token"))
            put("code_challenge_methods_supported", strings("S256"))
            put("token_endpoint_auth_methods_supported", strings("none"))
            put("revocation_endpoint_auth_methods_supported", strings("none"))
            put("scopes_supported", strings(OAuthService.SCOPE))
            put("client_id_metadata_document_supported", true)
            put("authorization_response_iss_parameter_supported", true)
        }
    }
}

private suspend fun ApplicationCall.handleRegistration(oauth: OAuthService) {
    val length = request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
    val body = if (length != null && length <= MAX_REGISTRATION) receiveText() else null
    val json = body?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() } as? JsonObject
    if (json == null) {
        respondOAuthError("invalid_client_metadata", "Send a JSON object with a Content-Length under 16 KB")
        return
    }
    val uris = (json["redirect_uris"] as? JsonArray)?.map { (it as? JsonPrimitive)?.content.orEmpty() }.orEmpty()
    try {
        val client = oauth.register((json["client_name"] as? JsonPrimitive)?.content, uris)
        respondJson(HttpStatusCode.Created) {
            put("client_id", client.clientId)
            put("client_name", client.name)
            put("redirect_uris", buildJsonArray { client.redirectUris.forEach { add(it) } })
            put("grant_types", strings("authorization_code", "refresh_token"))
            put("response_types", strings("code"))
            put("token_endpoint_auth_method", "none")
        }
    } catch (e: OAuthException) {
        respondOAuthError(e.error, e.description)
    }
}

private suspend fun ApplicationCall.handleToken(oauth: OAuthService, form: Parameters) {
    fun field(name: String) = form[name] ?: throw OAuthException("invalid_request", "$name is required")
    try {
        oauth.requireResource(form["resource"])
        val tokens = when (form["grant_type"]) {
            "authorization_code" ->
                oauth.exchangeCode(field("code"), field("client_id"), field("redirect_uri"), field("code_verifier"))
            "refresh_token" -> oauth.refresh(field("refresh_token"), field("client_id"))
            else -> throw OAuthException("unsupported_grant_type", "Use authorization_code or refresh_token")
        }
        respondJson {
            put("access_token", tokens.accessToken)
            put("token_type", "Bearer")
            put("expires_in", tokens.expiresInSeconds)
            put("refresh_token", tokens.refreshToken)
            put("scope", tokens.scope)
        }
    } catch (e: OAuthException) {
        respondOAuthError(e.error, e.description)
    }
}

/** A validated authorization request. Built from the query on GET and again from the form on POST. */
private data class AuthorizationRequest(
    val client: OAuthClient,
    val redirectUri: String,
    val state: String?,
    val codeChallenge: String,
    val parameters: Parameters
)

private class AuthorizeEndpoint(
    private val config: TeamModeConfig,
    private val oauth: OAuthService,
    private val accounts: AccountService,
    private val auth: WebAuth
) {
    private val forwarded = listOf(
        "response_type", "client_id", "redirect_uri", "code_challenge", "code_challenge_method",
        "state", "scope", "resource"
    )

    /** Where the browser goes back to the client, with the issuer so the client can detect mix-ups. */
    private fun answer(redirectUri: String, state: String?, vararg values: Pair<String, String>): String =
        URLBuilder(redirectUri).apply {
            values.forEach { (name, value) -> parameters.append(name, value) }
            if (state != null) parameters.append("state", state)
            parameters.append("iss", config.baseUrl)
        }.buildString()

    /**
     * The request, or null after responding. An unknown client or redirect address is shown to the
     * person and never redirected to; other mistakes are reported back to the client.
     */
    private suspend fun validate(call: ApplicationCall, query: Parameters): AuthorizationRequest? {
        val client = query["client_id"]?.let { oauth.client(it) }
        val redirectUri = query["redirect_uri"]
        if (client == null || redirectUri == null || !client.accepts(redirectUri)) {
            call.respondPage(
                errorPage(
                    "The app that sent you here is not registered with this server, or asked to " +
                        "return to an address it did not register. Nothing was shared."
                ),
                HttpStatusCode.BadRequest
            )
            return null
        }
        val state = query["state"]
        val problem = when {
            query["response_type"] != "code" -> "unsupported_response_type" to "Only response_type=code"
            query["code_challenge_method"] != "S256" || !CHALLENGE.matches(query["code_challenge"].orEmpty()) ->
                "invalid_request" to "PKCE with code_challenge_method=S256 is required"
            else -> try {
                oauth.requireResource(query["resource"])
                null
            } catch (e: OAuthException) {
                e.error to e.description
            }
        }
        if (problem != null) {
            call.seeOther(answer(redirectUri, state, "error" to problem.first, "error_description" to problem.second))
            return null
        }
        return AuthorizationRequest(client, redirectUri, state, query["code_challenge"]!!, query)
    }

    suspend fun show(call: ApplicationCall) {
        // Sign-in and a team come first, so strangers cannot make this server fetch client documents.
        val signedIn = auth.requireSignedIn(call) ?: return
        val teams = accounts.teamsOf(signedIn.user.id)
        val mayCreate = accounts.canCreateTeam(signedIn.user.id)
        if (teams.isEmpty() && !mayCreate) {
            throw AccountException.forbidden("You are not in a team on this server. Ask for an invitation link")
        }
        val request = validate(call, call.request.queryParameters) ?: return
        val hidden = forwarded.mapNotNull { name -> request.parameters[name]?.let { name to it } }
        call.respondPage(
            consentPage(
                signedIn, request.client, request.redirectUri, teams, hidden, call.request.uri, mayCreate
            ),
            formRedirect = origin(request.redirectUri)
        )
    }

    suspend fun decide(call: ApplicationCall) {
        val (signedIn, fields) = auth.form(call)
        val request = validate(call, fields) ?: return
        if (fields["decision"] != "approve") {
            call.seeOther(answer(request.redirectUri, request.state, "error" to "access_denied"))
            return
        }
        val teamId = fields["team_id"] ?: throw AccountException.invalid("Choose a team")
        val code = oauth.authorize(
            Approval(request.client, signedIn.user.id, teamId, request.redirectUri, request.codeChallenge)
        )
        call.seeOther(answer(request.redirectUri, request.state, "code" to code))
    }

    private fun origin(uri: String): String {
        val parsed = URI(uri)
        val port = if (parsed.port == -1) "" else ":${parsed.port}"
        return "${parsed.scheme}://${parsed.host}$port"
    }
}

fun Route.oauthRoutes(
    config: TeamModeConfig,
    oauth: OAuthService,
    accounts: AccountService,
    auth: WebAuth,
    limiter: RateLimiter,
    registrationLimiter: RateLimiter
) {
    val authorize = AuthorizeEndpoint(config, oauth, accounts, auth)

    suspend fun ApplicationCall.refuseOver(limit: RateLimiter, key: String): Boolean {
        if (limit.allow(key)) return false
        response.header(HttpHeaders.RetryAfter, "60")
        respondOAuthError("temporarily_unavailable", "Too many requests", HttpStatusCode.TooManyRequests)
        return true
    }

    suspend fun ApplicationCall.limited(limit: RateLimiter, bucket: String) =
        refuseOver(limit, "$bucket:${clientAddress(config)}")

    /**
     * Whoever holds a token or code this server issued is counted by their own sign-in, so that
     * callers sharing an address (or a proxy's) cannot use up each other's refreshes. The client id
     * would not tell them apart: every Claude Code install sends the same one.
     */
    suspend fun ApplicationCall.limitedByGrant(secret: String?, bucket: String): Boolean {
        val grant = secret?.let { oauth.grantOf(it) } ?: return limited(limiter, bucket)
        return refuseOver(limiter, "$bucket-grant:$grant")
    }

    metadataRoutes(config)

    post("/oauth/register") {
        if (!call.limited(registrationLimiter, "register")) call.handleRegistration(oauth)
    }

    get("/oauth/authorize") {
        if (!call.limited(limiter, "authorize")) call.handlingAccountErrors { authorize.show(call) }
    }

    post("/oauth/authorize") {
        call.handlingAccountErrors { authorize.decide(call) }
    }

    post("/oauth/token") {
        val form = call.receiveParameters()
        if (!call.limitedByGrant(form["refresh_token"] ?: form["code"], "token")) call.handleToken(oauth, form)
    }

    post("/oauth/revoke") {
        val form = call.receiveParameters()
        val token = form["token"]
        if (call.limitedByGrant(token, "revoke")) return@post
        val clientId = form["client_id"]
        if (token == null || clientId == null) {
            call.respondOAuthError("invalid_request", "token and client_id are required")
            return@post
        }
        oauth.revoke(token, clientId)
        call.respondJson { }
    }
}
