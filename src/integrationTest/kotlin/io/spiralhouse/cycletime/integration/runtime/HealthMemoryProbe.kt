package io.spiralhouse.cycletime.integration.runtime

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.spiralhouse.cycletime.application.services.SessionApplicationService
import io.spiralhouse.cycletime.infrastructure.database.DatabaseProvider
import io.spiralhouse.cycletime.infrastructure.health.HealthCheckService
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory

private const val PIECE = 64 * 1024 // straight into the old generation
private const val SMALL_PIECE = 8 * 1024 // into the young one

/** The program [HealthMemoryTest] runs: it fills its heap as the scenario says, then asks for the health. */
fun main(args: Array<String>) {
    val database = mockk<DatabaseProvider> { every { isReady() } returns true }
    val sessions = mockk<SessionApplicationService> { coEvery { getSessionCount() } returns 0 }
    val service = HealthCheckService(database, mockk(), sessions)
    runBlocking { service.checkSystemHealth() } // load everything while there is room

    val old = ManagementFactory.getMemoryPoolMXBeans().single { it.name == "Tenured Gen" }
    val kept = ArrayList<ByteArray>()
    while (old.usage.used < old.usage.max * 0.95) kept.add(ByteArray(PIECE))

    val runtime = Runtime.getRuntime()
    fun inUse() = ((runtime.totalMemory() - runtime.freeMemory()) * 100 / runtime.maxMemory()).toInt()
    when (args.single()) {
        // What a burst leaves behind: nothing needs these any more, and nothing has collected them
        "garbage" -> {
            kept.clear()
            var allocated = 0L
            while (inUse() <= 91) {
                allocated += ByteArray(SMALL_PIECE).size
                check(allocated < runtime.maxMemory()) { "Java collects before the heap is ${inUse()} % full" }
            }
        }
        // Still needed, and a collection has found that out
        "live" -> System.gc()
    }

    val occupied = inUse()
    val memory = runBlocking { service.checkSystemHealth() }.checks.getValue("memory")
    println("memory ${memory.status} $occupied")
    check(args.single() == "garbage" || kept.isNotEmpty())
}
