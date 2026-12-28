package io.spiralhouse.cycletime.mcp.sdk

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentHashMap

/**
 * The calls being worked on. A call keeps its place until its work ends, also when the caller has
 * gone, so that sending calls and hanging up cannot pile up work.
 */
internal class CallsInProgress(private val perCaller: Int) {
    private val byCaller = ConcurrentHashMap<String, Int>()
    private val total = MutableStateFlow(0)

    /** Runs [work] in a place of [caller]'s, or returns null when all are taken. No caller, no limit. */
    suspend fun <T : Any> run(caller: String?, work: suspend () -> T): T? {
        if (caller != null && byCaller.merge(caller, 1, Int::plus)!! > perCaller) {
            leave(caller)
            return null
        }
        total.update { it + 1 }
        try {
            return work()
        } finally {
            total.update { it - 1 }
            caller?.let(::leave)
        }
    }

    suspend fun awaitNone() {
        total.first { it == 0 }
    }

    private fun leave(caller: String) {
        byCaller.compute(caller) { _, count -> count?.minus(1)?.takeIf { it > 0 } }
    }
}
