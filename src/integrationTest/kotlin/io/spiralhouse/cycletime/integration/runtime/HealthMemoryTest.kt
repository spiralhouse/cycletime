package io.spiralhouse.cycletime.integration.runtime

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import java.util.concurrent.TimeUnit

/** What /health says about memory, asked in a JVM of its own whose small heap the test may fill. */
class HealthMemoryTest : StringSpec({

    "a heap full of garbage nobody has collected yet is not a shortage of memory" {
        val (status, inUse) = ask("garbage")

        inUse shouldBeGreaterThan 90
        status shouldNotBe "UNHEALTHY"
    }

    "memory still in use after a collection is a shortage" {
        ask("live").first shouldBe "UNHEALTHY"
    }
})

/** The memory status, and how much of the heap was occupied when it was asked for, in percent. */
private fun ask(scenario: String): Pair<String, Int> {
    val java = ProcessHandle.current().info().command().get()
    // The collector a small server gets, with sizes fixed so that the heap fills the same way each time.
    // The last two put the probe's arrays straight into the old generation, with no collection on the way
    val heap = listOf(
        "-XX:+UseSerialGC", "-Xms128m", "-Xmx128m", "-XX:NewSize=32m", "-XX:MaxNewSize=32m",
        "-XX:-UseTLAB", "-XX:PretenureSizeThreshold=32k"
    )
    val classpath = System.getProperty("java.class.path")
    val main = "io.spiralhouse.cycletime.integration.runtime.HealthMemoryProbeKt"
    val process = ProcessBuilder(listOf(java) + heap + listOf("-cp", classpath, main, scenario))
        .redirectError(ProcessBuilder.Redirect.INHERIT)
        .apply { environment().keys.removeAll(setOf("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS")) }
        .start()
    check(process.waitFor(2, TimeUnit.MINUTES)) { process.destroyForcibly(); "the probe did not finish" }
    val answer = process.inputReader().readLines().single { it.startsWith("memory ") }.split(' ')
    return answer[1] to answer[2].toInt()
}
