package io.spiralhouse.cycletime.integration.runtime

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import kotlinx.serialization.json.put
import java.nio.file.Files

class DashboardLogoutTest : StringSpec({
    lateinit var program: Program

    beforeEach { program = Program() }
    afterEach { program.close() }

    fun signIn(): Pair<String, String> {
        val link = program.run("dashboard", "--no-open").out.lines().first { it.startsWith("http") }
        val path = link.substringAfter("//").let { "/" + it.substringAfter('/') }
        val cookie = program.http(path).headers().firstValue("set-cookie").get().substringBefore(';')
        return cookie.substringBefore('=') to cookie.substringAfter('=')
    }

    fun status(cookie: Pair<String, String>) =
        program.http("/api/v1/dashboard", headers = mapOf("Cookie" to "${cookie.first}=${cookie.second}"))
            .statusCode()

    "signing out ends that browser's session on the server, for good" {
        val first = program.serve()
        val leaving = signIn()
        val staying = signIn()
        status(leaving) shouldBe 200

        program.http("/auth/logout", "POST", mapOf("Cookie" to "${leaving.first}=${leaving.second}"))

        status(leaving) shouldBe 401
        status(staying) shouldBe 200

        first.destroy()
        first.waitFor()
        program.serve()
        // The test's server takes any free port, and the cookie is named for it.
        val name = "cycletime_local_${program.server()!!.second}"
        status(name to leaving.second) shouldBe 401
        status(name to staying.second) shouldBe 200
    }

    "a signed-in browser cannot act under a local agent's session name" {
        program.serve()
        val bridge = program.bridge().initialize()
        bridge.tool("project_create_project") { put("name", "Held") }
        val clients = { Files.readString(program.home.resolve("clients.json")) }
        val agent = clients().substringAfter('"').substringBefore('"')
        val cookie = signIn()

        val response = program.http(
            "/api/session/release", "POST",
            mapOf(
                "Cookie" to "${cookie.first}=${cookie.second}",
                "Origin" to "http://127.0.0.1:${program.server()!!.second}",
                "X-CycleTime-Client-Session" to agent
            )
        )

        response.statusCode() shouldBe 204
        clients() shouldContain agent
        bridge.close()
    }

    "the cookie is named for the port, so two servers on localhost keep their own" {
        program.serve()
        val cookie = signIn()
        cookie.first shouldStartWith "cycletime_local_"
        cookie.first shouldBe "cycletime_local_${program.server()!!.second}"
    }
})
