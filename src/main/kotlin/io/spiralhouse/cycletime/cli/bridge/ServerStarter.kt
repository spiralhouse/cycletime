package io.spiralhouse.cycletime.cli.bridge

import io.spiralhouse.cycletime.cli.ServerFiles
import io.spiralhouse.cycletime.cli.ServerInfo
import io.spiralhouse.cycletime.cli.compareVersions
import io.spiralhouse.cycletime.cli.stopServer
import io.spiralhouse.cycletime.infrastructure.config.DataHome
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption

class ServerStartFailed(message: String) : IOException(message)

/** Finds the one server of this data home, starting or replacing it when needed. */
class ServerStarter(
    private val home: DataHome,
    private val version: String,
    private val log: (String) -> Unit
) {
    private val files = ServerFiles(home)
    private val monitor = Any()

    /** A server that is up and not older than this program, or null. Starts nothing. */
    fun current(): ServerInfo? = files.running()?.takeUnless { compareVersions(it.version, version) < 0 }

    /** [current], after starting one if need be. */
    fun ensure(): ServerInfo = current() ?: synchronized(monitor) {
        withStartLock {
            current() ?: run {
                val old = files.running()
                if (old != null) {
                    log("Replacing CycleTime ${old.version} (process ${old.pid}) with $version")
                    if (!stopServer(files, old)) {
                        throw ServerStartFailed("The older CycleTime server (process ${old.pid}) did not stop")
                    }
                }
                start()
            }
        }
    }

    /** Only one of several bridges starts a server; the others wait here and then find it. */
    private fun <T> withStartLock(block: () -> T): T {
        home.prepare()
        return FileChannel.open(home.startLock, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use {
            val lock = it.lock()
            try {
                block()
            } finally {
                lock.release()
            }
        }
    }

    private fun start(): ServerInfo {
        Files.deleteIfExists(home.startError)
        // A server may be holding the lock and still on its way up: then only wait.
        val process = if (files.isLocked()) null else spawn()
        val deadline = System.nanoTime() + START_TIMEOUT_NANOS
        var quietSince: Long? = null
        while (System.nanoTime() < deadline) {
            current()?.let { return it }
            startError()?.let { throw ServerStartFailed(it) }
            // The process is gone and nobody holds the lock: it died without saying why.
            if (process != null && !process.isAlive && !files.isLocked()) {
                val since = quietSince ?: System.nanoTime().also { quietSince = it }
                if (System.nanoTime() - since > QUIET_NANOS) break
            } else {
                quietSince = null
            }
            Thread.sleep(POLL_MILLIS)
        }
        throw ServerStartFailed(startError() ?: "The server did not come up. See ${home.logs}")
    }

    private fun startError(): String? =
        runCatching { Files.readString(home.startError).trim() }.getOrNull()?.takeIf { it.isNotEmpty() }

    /**
     * Starts `serve` as a process that outlives this one. Returns the process when it is the
     * server itself, so that its death can be noticed.
     */
    private fun spawn(): Process? {
        val command = serverCommand()
        val output = home.logs.resolve("server.out").toFile()
        val setsid = onPath("setsid")
        val bash = Paths.get("/bin/bash").takeIf(Files::isExecutable)
        // Its own session or process group, so that closing the terminal or the client
        // does not take the server with it.
        val wrapped = when {
            setsid != null -> listOf(setsid.toString()) + command
            bash != null -> listOf(
                bash.toString(), "-c", "set -m; trap '' HUP; \"\$@\" </dev/null &", "cycletime"
            ) + command
            else -> command
        }
        val builder = ProcessBuilder(wrapped)
            .directory(home.root.toFile())
            .redirectInput(ProcessBuilder.Redirect.from(File(NULL_DEVICE)))
            .redirectOutput(output)
            .redirectErrorStream(true)
        val environment = builder.environment()
        // Settings that belong to whatever project the agent is working in, not to CycleTime.
        PROJECT_VARIABLES.forEach(environment::remove)
        environment["CYCLETIME_HOME"] = home.root.toString()
        environment["CYCLETIME_MODE"] = "local"
        environment["CYCLETIME_CONSOLE_LEVEL"] = "OFF"
        val process = builder.start()
        return process.takeIf { setsid != null || bash == null }
    }

    /** This same program, asked to serve. */
    private fun serverCommand(): List<String> {
        val own = ProcessHandle.current().info().command().orElse(null)
        if (System.getProperty("org.graalvm.nativeimage.imagecode") != null) {
            val binary = own ?: throw ServerStartFailed("Cannot find the path of the CycleTime binary")
            return listOf(binary, "serve", "--daemon")
        }
        val java = own ?: Paths.get(System.getProperty("java.home"), "bin", "java").toString()
        val classpath = System.getProperty("java.class.path").split(File.pathSeparator)
            .joinToString(File.pathSeparator) { File(it).absolutePath }
        val inherited = listOf("cycletime.version").mapNotNull { name ->
            System.getProperty(name)?.let { "-D$name=$it" }
        }
        return listOf(java, "-Xmx512m") + inherited +
            listOf("-cp", classpath, "io.spiralhouse.cycletime.cli.MainKt", "serve", "--daemon")
    }

    private fun onPath(name: String): Path? = System.getenv("PATH").orEmpty().split(File.pathSeparator)
        .filter { it.isNotBlank() }
        .map { Paths.get(it, name) }
        .firstOrNull(Files::isExecutable)

    companion object {
        private const val NULL_DEVICE = "/dev/null"
        private const val POLL_MILLIS = 50L
        private const val START_TIMEOUT_NANOS = 60_000_000_000L
        private const val QUIET_NANOS = 2_000_000_000L
        private val PROJECT_VARIABLES = listOf(
            "DATABASE_URL", "DATABASE_DRIVER", "DATABASE_LOGGING", "DATABASE_MAX_POOL_SIZE",
            "DATABASE_MIN_POOL_SIZE", "PORT", "HOST", "MCP_ENABLED", "METRICS_ENABLED",
            "OPENAPI_ENABLED", "KTOR_DEVELOPMENT", "SESSION_SECRET", "CORS_ALLOWED_ORIGINS",
            "RETENTION_PERIOD", "RETENTION_ENABLE_AUTO_PURGE", "RETENTION_PURGE_SCHEDULE_CRON"
        )
    }
}
