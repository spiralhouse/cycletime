package io.spiralhouse.cycletime.accounts

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.forms.submitForm
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.spiralhouse.cycletime.accounts.oauth.Approval
import io.spiralhouse.cycletime.accounts.oauth.HttpClientMetadataFetcher
import io.spiralhouse.cycletime.accounts.oauth.OAuthException
import io.spiralhouse.cycletime.accounts.oauth.OAuthService
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.KeyStore
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.io.path.Path
import kotlin.time.Duration.Companion.days

private const val PASSWORD = "test-password"
private const val OAUTH_PER_MINUTE = 120

/** An https server for [name], with a certificate made for the test, that counts who reaches it. */
private class DocumentHost(name: String) : AutoCloseable {
    private val keys: KeyStore = run {
        val file = Files.createTempDirectory("tls").resolve("keys.p12").toString()
        ProcessBuilder(
            Path(System.getProperty("java.home"), "bin", "keytool").toString(), "-genkeypair", "-alias", "host",
            "-keyalg", "RSA", "-keysize", "2048", "-dname", "CN=$name", "-ext", "SAN=dns:$name",
            "-validity", "2", "-storetype", "PKCS12", "-keystore", file, "-storepass", PASSWORD
        ).inheritIO().start().waitFor() shouldBe 0
        KeyStore.getInstance("PKCS12").apply { Path(file).toFile().inputStream().use { load(it, PASSWORD.toCharArray()) } }
    }
    private val server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    var requests = 0
        private set
    var redirect = false

    val trust: X509TrustManager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        .apply { init(keys) }.trustManagers.filterIsInstance<X509TrustManager>().single()
    val url = "https://$name:${run { start(); server.address.port }}/client.json"

    private fun start() {
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            .apply { init(keys, PASSWORD.toCharArray()) }.keyManagers
        server.httpsConfigurator = HttpsConfigurator(SSLContext.getInstance("TLS").apply { init(managers, null, null) })
        server.createContext("/") { exchange ->
            requests++
            if (redirect) {
                exchange.responseHeaders.add("Location", url)
                exchange.sendResponseHeaders(302, -1)
            } else {
                val body = """{"client_id":"$url","client_name":"Agent","redirect_uris":["http://localhost/cb"]}"""
                exchange.sendResponseHeaders(200, body.length.toLong())
                exchange.responseBody.use { it.write(body.toByteArray()) }
            }
            exchange.close()
        }
        server.start()
    }

    override fun close() = server.stop(0)
}

private val LOOPBACK: InetAddress = InetAddress.getByName("127.0.0.1")

private suspend fun OAuthService.signIn(userId: String, teamId: String): Pair<String, String> {
    val client = register("Agent", listOf("http://localhost/cb"))
    val verifier = "v".repeat(43)
    val code = authorize(
        Approval(client, userId, teamId, "http://localhost/cb", Secrets.base64Url(Secrets.sha256(verifier)))
    )
    return client.clientId to exchangeCode(code, client.clientId, "http://localhost/cb", verifier).refreshToken
}

class HardeningTest : StringSpec({

    "an anonymous caller at a shared address cannot use up anyone's token refresh" {
        TeamFixture().use { fixture ->
            val ann = fixture.user("ann")
            val team = fixture.server.accounts.createTeam(ann.id, "Red")
            val (clientId, refreshToken) = fixture.server.oauth.signIn(ann.id, team.id)
            fixture.web {
                suspend fun refresh(token: String) = client.submitForm("/oauth/token", parameters {
                    append("grant_type", "refresh_token")
                    append("refresh_token", token)
                    append("client_id", clientId)
                })
                repeat(OAUTH_PER_MINUTE) { refresh("made-up-$it") }
                refresh("made-up").status shouldBe HttpStatusCode.TooManyRequests

                val answer = refresh(refreshToken)
                answer.status shouldBe HttpStatusCode.OK
                answer.bodyAsText().contains("access_token") shouldBe true
            }
        }
    }

    "a refresh token works for ninety days from sign-in, however often it is rotated" {
        TeamFixture().use { fixture ->
            val ann = fixture.user("ann")
            val team = fixture.server.accounts.createTeam(ann.id, "Red")
            val oauth = fixture.server.oauth
            var (clientId, token) = oauth.signIn(ann.id, team.id)
            repeat(4) {
                fixture.time.advance(20.days)
                token = oauth.refresh(token, clientId).refreshToken
            }
            fixture.time.advance(11.days)
            runCatching { oauth.refresh(token, clientId) }.exceptionOrNull()!!::class shouldBe OAuthException::class
        }
    }

    "client metadata is fetched from the address that was checked, under the name's certificate" {
        DocumentHost("client.example").use { host ->
            var lookups = 0
            val fetcher = HttpClientMetadataFetcher(
                resolve = { lookups++; listOf(LOOPBACK) }, permitted = { true }, trust = host.trust
            )
            // client.example has no address of its own, so only the checked one can have answered.
            fetcher.fetch(host.url)?.name shouldBe "Agent"
            lookups shouldBe 1

            host.redirect = true
            fetcher.fetch(host.url) shouldBe null
            host.requests shouldBe 2

            val wrongName = host.url.replace("client.example", "other.example")
            fetcher.fetch(wrongName) shouldBe null
            host.requests shouldBe 2
        }
    }

    "a name that resolves to a private address is never connected to" {
        DocumentHost("client.example").use { host ->
            val fetcher = HttpClientMetadataFetcher(resolve = { listOf(LOOPBACK) }, trust = host.trust)
            fetcher.fetch(host.url) shouldBe null
            host.requests shouldBe 0
        }
    }
})
