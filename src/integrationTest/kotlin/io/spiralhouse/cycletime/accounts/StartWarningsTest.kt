package io.spiralhouse.cycletime.accounts

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.string.shouldContain

private fun config(vararg extra: Pair<String, String>): TeamModeConfig {
    val environment = mapOf(
        "CYCLETIME_BASE_URL" to "https://tasks.example.com",
        "SESSION_SECRET" to "s".repeat(32),
        "GITHUB_CLIENT_ID" to "id",
        "GITHUB_CLIENT_SECRET" to "secret"
    ) + extra
    return TeamModeConfig.fromEnvironment(environment::get)
}

class StartWarningsTest : StringSpec({

    "behind a trusted proxy, with room for connections, there is nothing to say" {
        config("CYCLETIME_TRUST_PROXY" to "true").startWarnings(65_536).shouldBeEmpty()
    }

    "without a trusted proxy the server says to put one in front, wherever it listens" {
        for (host in listOf("0.0.0.0", "127.0.0.1")) {
            config("HOST" to host).startWarnings(65_536).single() shouldContain "reverse proxy"
        }
        config("CYCLETIME_BASE_URL" to "http://localhost").startWarnings(65_536) shouldHaveSize 1
        config("CYCLETIME_BASE_URL" to "http://localhost", "HOST" to "127.0.0.1").startWarnings(null)
            .shouldBeEmpty()
    }

    "a low open-file limit is named" {
        config("CYCLETIME_TRUST_PROXY" to "true").startWarnings(1024).single() shouldContain "1024"
    }
})
