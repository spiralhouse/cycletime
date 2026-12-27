package io.spiralhouse.cycletime.accounts

import io.spiralhouse.cycletime.domain.services.TimeProvider
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** Fixed-window request counting per key, in memory: one team server is one process. */
class RateLimiter(
    private val time: TimeProvider,
    private val limit: Int,
    private val window: Duration = 1.minutes
) {
    private data class Window(val start: Long, val count: Int)

    private val windows = ConcurrentHashMap<String, Window>()

    fun allow(key: String): Boolean {
        val now = time.now().toEpochMilliseconds()
        val length = window.inWholeMilliseconds
        if (windows.size > MAX_KEYS) windows.entries.removeIf { now - it.value.start >= length }
        val current = windows.compute(key) { _, previous ->
            if (previous == null || now - previous.start >= length) {
                Window(now, 1)
            } else {
                previous.copy(count = previous.count + 1)
            }
        }!!
        return current.count <= limit
    }

    private companion object {
        const val MAX_KEYS = 10_000
    }
}
