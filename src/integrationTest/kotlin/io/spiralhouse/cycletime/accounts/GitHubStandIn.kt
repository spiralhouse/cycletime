package io.spiralhouse.cycletime.accounts

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.ktor.http.Parameters
import io.ktor.http.encodeURLParameter
import io.ktor.http.parseQueryString
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/** A local HTTP server that answers the three OAuth requests the way github.com does. */
class GitHubStandIn(private val clientId: String = "id", private val clientSecret: String = "secret") : AutoCloseable {
    enum class Fault { NONE, SILENT, SERVER_ERROR, PROFILE_REFUSED, PROFILE_GARBLED }

    var fault = Fault.NONE

    /** Who is signed in at the stand-in. */
    var login = "octo"

    /** The paths asked for, in order. */
    val requests = CopyOnWriteArrayList<String>()

    private val codes = ConcurrentHashMap<String, String>()
    private val tokens = ConcurrentHashMap<String, String>()
    private val closing = CountDownLatch(1)
    private val threads = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    val url: String get() = "http://127.0.0.1:${server.address.port}"

    init {
        server.executor = threads
        server.createContext("/") { exchange -> exchange.use(::answer) }
        server.start()
    }

    /** A code as GitHub hands one to the browser after the person agrees. */
    fun codeFor(login: String): String = UUID.randomUUID().toString().also { codes[it] = login }

    private fun answer(exchange: HttpExchange) {
        val path = exchange.requestURI.path
        requests += path
        if (fault == Fault.SILENT) return closing.await()
        if (fault == Fault.SERVER_ERROR) return exchange.reply(502, "<html>Unicorn!</html>")
        when (path) {
            "/login/oauth/authorize" -> authorize(exchange)
            "/login/oauth/access_token" -> accessToken(exchange)
            "/user" -> user(exchange)
            else -> exchange.reply(404, """{"message":"Not Found"}""")
        }
    }

    private fun authorize(exchange: HttpExchange) {
        val asked = parseQueryString(exchange.requestURI.rawQuery.orEmpty())
        if (asked["client_id"] != clientId) return exchange.reply(404, "")
        val back = "${asked["redirect_uri"]}?code=${codeFor(login)}&state=${asked["state"]!!.encodeURLParameter()}"
        exchange.responseHeaders.add("Location", back)
        exchange.sendResponseHeaders(302, -1)
    }

    /** GitHub answers a refused exchange with status 200 and an `error` field. */
    private fun accessToken(exchange: HttpExchange) {
        val form: Parameters = parseQueryString(exchange.requestBody.readBytes().decodeToString())
        if (form["client_id"] != clientId || form["client_secret"] != clientSecret) {
            return exchange.reply(200, """{"error":"incorrect_client_credentials"}""")
        }
        val login = form["code"]?.let(codes::remove)
            ?: return exchange.reply(200, """{"error":"bad_verification_code"}""")
        val token = "gho_" + UUID.randomUUID()
        tokens[token] = login
        exchange.reply(200, """{"access_token":"$token","token_type":"bearer","scope":"read:user"}""")
    }

    /** GitHub refuses API requests that name no user agent. */
    private fun user(exchange: HttpExchange) {
        if (exchange.requestHeaders.getFirst("User-Agent").isNullOrBlank()) return exchange.reply(403, "{}")
        val token = exchange.requestHeaders.getFirst("Authorization").orEmpty().removePrefix("Bearer ")
        val login = tokens[token].takeUnless { fault == Fault.PROFILE_REFUSED }
            ?: return exchange.reply(401, """{"message":"Bad credentials"}""")
        if (fault == Fault.PROFILE_GARBLED) return exchange.reply(200, "{\"login\":")
        exchange.reply(200, """{"id":${login.hashCode()},"login":"$login","name":null,"plan":{"name":"free"}}""")
    }

    private fun HttpExchange.reply(status: Int, body: String) {
        val bytes = body.toByteArray()
        responseHeaders.add("Content-Type", "application/json")
        sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) responseBody.write(bytes)
    }

    override fun close() {
        closing.countDown()
        server.stop(0)
        threads.shutdown()
    }
}
