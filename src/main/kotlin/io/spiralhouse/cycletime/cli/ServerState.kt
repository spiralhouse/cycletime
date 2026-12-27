package io.spiralhouse.cycletime.cli

import io.spiralhouse.cycletime.infrastructure.config.DataHome
import io.spiralhouse.cycletime.infrastructure.config.writePrivateFile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.StandardOpenOption

/** The running server, as it describes itself in `server.json`. */
data class ServerInfo(val pid: Long, val port: Int, val version: String, val startedAt: String)

/** File locks belong to the whole process, so only one thread may look at a time. */
private val lockGuard = Any()

private fun openLockFile(home: DataHome): FileChannel {
    home.prepare()
    return FileChannel.open(
        home.serverLock,
        StandardOpenOption.CREATE,
        StandardOpenOption.READ,
        StandardOpenOption.WRITE
    )
}

/**
 * Whether some process holds the server lock. Asks with a shared lock, so that two askers do
 * not mistake each other for a server.
 */
private fun heldExclusively(channel: FileChannel): Boolean = try {
    val shared = channel.tryLock(0, Long.MAX_VALUE, true)
    shared?.release()
    shared == null
} catch (_: OverlappingFileLockException) {
    true
}

/** Held for the whole life of the one server, or of a command that needs there to be none. */
class ServerLock private constructor(
    private val channel: FileChannel,
    private val lock: FileLock
) : AutoCloseable {
    override fun close() {
        runCatching { lock.release() }
        runCatching { channel.close() }
    }

    companion object {
        private const val ATTEMPTS = 500
        private const val PAUSE_MILLIS = 10L

        /** The lock, or null if a server already holds it. */
        fun tryAcquire(home: DataHome): ServerLock? = synchronized(lockGuard) {
            val channel = openLockFile(home)
            repeat(ATTEMPTS) {
                val lock = try {
                    channel.tryLock()
                } catch (_: OverlappingFileLockException) {
                    null
                }
                if (lock != null) {
                    // Whatever server.json says now describes a server that is gone.
                    Files.deleteIfExists(home.serverFile)
                    return@synchronized ServerLock(channel, lock)
                }
                if (heldExclusively(channel)) {
                    channel.close()
                    return@synchronized null
                }
                // Somebody is only looking. Try again.
                Thread.sleep(PAUSE_MILLIS)
            }
            channel.close()
            null
        }
    }
}

/** What can be learned about the server from the data home. */
class ServerFiles(private val home: DataHome) {
    fun isLocked(): Boolean = synchronized(lockGuard) {
        if (!Files.exists(home.serverLock)) return false
        RandomAccessFile(home.serverLock.toFile(), "rw").use { heldExclusively(it.channel) }
    }

    /**
     * The server that is up, or null. The lock is what makes this trustworthy: a `server.json`
     * left by a killed server names a port that anything may be listening on by now, and the
     * token must never be sent there.
     */
    fun running(): ServerInfo? = if (isLocked()) read() else null

    private fun read(): ServerInfo? = runCatching {
        val json = Json.parseToJsonElement(Files.readString(home.serverFile)).jsonObject
        fun field(name: String) = json.getValue(name).jsonPrimitive.content
        ServerInfo(field("pid").toLong(), field("port").toInt(), field("version"), field("startedAt"))
    }.getOrNull()

    fun write(info: ServerInfo) {
        val json = buildJsonObject {
            put("pid", info.pid)
            put("port", info.port)
            put("version", info.version)
            put("startedAt", info.startedAt)
        }
        writePrivateFile(home.serverFile, json.toString())
    }
}

/** Negative, zero or positive as [one] is older than, the same as, or newer than [other]. */
fun compareVersions(one: String, other: String): Int {
    fun numbers(version: String) = Regex("^\\d+(\\.\\d+)*").find(version.trim().removePrefix("v"))
        ?.value?.split('.')?.map { it.toLongOrNull() ?: 0 }.orEmpty()
    val a = numbers(one)
    val b = numbers(other)
    for (i in 0 until maxOf(a.size, b.size)) {
        val difference = a.getOrElse(i) { 0 }.compareTo(b.getOrElse(i) { 0 })
        if (difference != 0) return difference
    }
    return 0
}

/** Asks a server to stop and waits until it has let go of the lock. */
fun stopServer(files: ServerFiles, info: ServerInfo, timeoutMillis: Long = 20_000): Boolean {
    ProcessHandle.of(info.pid).ifPresent { it.destroy() }
    val deadline = System.nanoTime() + timeoutMillis * 1_000_000
    while (files.isLocked()) {
        if (System.nanoTime() > deadline) return false
        Thread.sleep(50)
    }
    return true
}
