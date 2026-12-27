package io.spiralhouse.cycletime.infrastructure.presence

import io.spiralhouse.cycletime.domain.services.TimeProvider
import io.spiralhouse.cycletime.infrastructure.config.writePrivateFile
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.math.abs
import kotlin.time.Duration.Companion.minutes

/** A process on this machine. The start time tells it apart from a later one with the same id. */
data class ClientProcess(val pid: Long, val startedMillis: Long) {
    override fun toString(): String = "$pid:$startedMillis"

    fun isRunning(): Boolean {
        val handle = ProcessHandle.of(pid).orElse(null) ?: return false
        if (!handle.isAlive || isZombie(pid)) return false
        val started = handle.info().startInstant().map { it.toEpochMilli() }.orElse(0)
        return started == 0L || startedMillis == 0L || abs(started - startedMillis) <= START_TOLERANCE_MILLIS
    }

    companion object {
        /** Linux derives start times from the boot time, which clock corrections move a little. */
        private const val START_TOLERANCE_MILLIS = 2_000
        private val FORMAT = Regex("(\\d{1,10}):(\\d{1,16})")

        fun parse(text: String): ClientProcess? = FORMAT.matchEntire(text)?.destructured?.let { (pid, started) ->
            ClientProcess(pid.toLong(), started.toLong())
        }

        fun current(): ClientProcess = ProcessHandle.current().let { process ->
            ClientProcess(process.pid(), process.info().startInstant().map { it.toEpochMilli() }.orElse(0))
        }

        /** A killed process stays listed until its parent collects it. */
        private fun isZombie(pid: Long): Boolean = runCatching {
            Files.readString(Paths.get("/proc/$pid/stat")).substringAfterLast(')').trimStart().startsWith("Z")
        }.getOrDefault(false)
    }
}

/**
 * Which agent sessions belong to which local bridge process, so that a session that ended
 * without saying so (closed terminal, kill, reboot) is noticed at once rather than after a
 * timeout. Kept in a file, because a bridge can die while the server is down.
 */
class ClientPresence(
    private val file: Path,
    private val timeProvider: TimeProvider
) {
    private val logger = LoggerFactory.getLogger(ClientPresence::class.java)
    private val mutex = Mutex()
    private val clients: MutableMap<String, ClientProcess> = load()
    private val lastSeen = mutableMapOf<String, kotlinx.datetime.Instant>()
    private var checkedInherited = false

    /** How many sessions have a running process, as of the last sweep. */
    val size: Int get() = clients.size

    /** Remembers [process] as the owner of [session], if it can be seen from here. */
    suspend fun register(session: String, process: ClientProcess) = mutex.withLock {
        // A process this server cannot see (another machine or container) must not look dead.
        if (clients[session] != process && process.isRunning()) {
            clients[session] = process
            save()
        }
    }

    suspend fun forget(session: String) = mutex.withLock {
        lastSeen.remove(session)
        if (clients.remove(session) != null) save()
    }

    /**
     * Calls [gone] for each session whose process has ended, and [alive] now and then for the
     * others. Others calling this wait until it is done, so none acts on a dead session's claim.
     *
     * The first call also passes to [gone] every one of [claimants] that no running process
     * owns: whatever claimed before this server started is over unless its bridge lives on.
     * That covers a restarted machine and clients whose sessions ended with the old server.
     */
    suspend fun sweep(
        claimants: suspend () -> Set<String>,
        gone: suspend (String) -> Unit,
        alive: suspend (String) -> Unit
    ) = mutex.withLock {
        if (!checkedInherited) {
            (claimants() - clients.keys).forEach { gone(it) }
            checkedInherited = true
        }
        val now = timeProvider.now()
        var changed = false
        for ((session, process) in clients.toList()) {
            try {
                if (!process.isRunning()) {
                    gone(session)
                    clients.remove(session)
                    lastSeen.remove(session)
                    changed = true
                } else if (lastSeen[session]?.let { now - it >= HEARTBEAT } != false) {
                    alive(session)
                    lastSeen[session] = now
                }
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (e: Exception) {
                // The request being served must not fail for this; the next one tries again.
                logger.warn("Could not update the session $session: ${e.message}")
            }
        }
        if (changed) save()
    }

    private fun load(): MutableMap<String, ClientProcess> = runCatching {
        Json.parseToJsonElement(Files.readString(file)).jsonObject
            .mapNotNull { (session, value) ->
                ClientProcess.parse(value.jsonPrimitive.content)?.let { session to it }
            }
            .toMap(mutableMapOf())
    }.getOrDefault(mutableMapOf())

    private fun save() {
        val json = buildJsonObject {
            clients.forEach { (session, process) -> put(session, JsonPrimitive(process.toString())) }
        }
        writePrivateFile(file, json.toString())
    }

    private companion object {
        val HEARTBEAT = 1.minutes
    }
}
