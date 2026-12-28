package io.spiralhouse.cycletime.unit.mcp.sdk

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.spiralhouse.cycletime.mcp.sdk.LiveSessions

class LiveSessionsTest : StringSpec({

    "a program's name is kept as long as its session, and only the session's own person sets it" {
        val sessions = LiveSessions(perCaller = 1, total = 10)
        sessions.used("ann", "first")
        sessions.introduce("ann", "first", "Claude Code")
        sessions.introduce("ben", "first", "Something else")
        sessions.program("first") shouldBe "Claude Code"

        sessions.used("ann", "second") shouldBe listOf("first")
        sessions.program("first").shouldBeNull()
        sessions.introduce("ann", "first", "Claude Code")
        sessions.program("first").shouldBeNull()
    }
})
