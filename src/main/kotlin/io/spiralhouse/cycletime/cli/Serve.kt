package io.spiralhouse.cycletime.cli

import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.spiralhouse.cycletime.ServerContext
import io.spiralhouse.cycletime.domain.services.BuildInfo
import io.spiralhouse.cycletime.domain.services.SystemTimeProvider
import io.spiralhouse.cycletime.infrastructure.config.RunMode
import io.spiralhouse.cycletime.infrastructure.config.RuntimeSettings
import io.spiralhouse.cycletime.infrastructure.config.writePrivateFile
import io.spiralhouse.cycletime.infrastructure.database.NewerDatabaseException
import io.spiralhouse.cycletime.infrastructure.database.UnusableDatabaseException
import io.spiralhouse.cycletime.infrastructure.database.rootReason
import io.spiralhouse.cycletime.missingTeamSettings
import io.spiralhouse.cycletime.module
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.system.exitProcess

const val EXIT_ERROR = 1
const val EXIT_USAGE = 2
const val EXIT_ALREADY_RUNNING = 3

private const val STOP_GRACE_MILLIS = 1_000L
private const val STOP_TIMEOUT_MILLIS = 8_000L
private const val BIND_TIMEOUT_MILLIS = 30_000L

/** Runs the server in the foreground until it is stopped. */
fun serve(daemon: Boolean): Int {
    val settings = try {
        RuntimeSettings.fromEnvironment(daemon = daemon)
    } catch (e: IllegalArgumentException) {
        System.err.println("CycleTime: ${e.message}")
        return EXIT_USAGE
    }
    if (settings.mode == RunMode.TEAM) {
        val missing = missingTeamSettings()
        if (missing.isNotEmpty()) {
            System.err.println("CycleTime cannot start in team mode:\n" + missing.joinToString("\n") { "  - $it" })
            return EXIT_USAGE
        }
    }

    val home = settings.home.prepare()
    val files = ServerFiles(home)
    val lock = ServerLock.tryAcquire(home)
    if (lock == null) {
        val other = files.running()
        val where = other?.let { " (process ${it.pid}, port ${it.port})" }.orEmpty()
        System.err.println("CycleTime is already running for $home$where. See `cycletime status`.")
        return EXIT_ALREADY_RUNNING
    }
    Files.deleteIfExists(home.startError)

    // Ktor's own hook would race with the one below.
    System.setProperty("io.ktor.server.engine.ShutdownHook", "false")
    val logger = LoggerFactory.getLogger("Server")
    settings.warnings.forEach { logger.warn(it) }
    if (!daemon) {
        legacyDatabaseNotice(Paths.get("").toAbsolutePath(), home)?.let { logger.warn(it) }
    }

    return try {
        run(settings, files, logger)
    } catch (e: Exception) {
        // A refusal that already says what to do is passed on word for word.
        val explained = generateSequence<Throwable>(e) { it.cause }
            .firstOrNull { it is UnusableDatabaseException || it is NewerDatabaseException }
        val reason = explained?.message ?: rootReason(e)
        logger.error("CycleTime could not start: $reason", e)
        runCatching { writePrivateFile(home.startError, reason + "\n") }
        System.err.println("CycleTime could not start: $reason")
        // Engine threads may still be up after a half start.
        lock.close()
        exitProcess(EXIT_ERROR)
    } finally {
        lock.close()
    }
}

private fun run(settings: RuntimeSettings, files: ServerFiles, logger: org.slf4j.Logger): Int {
    val time = SystemTimeProvider()
    val context = ServerContext.create(settings, time)
    val lastRequest = AtomicLong(System.nanoTime())
    context.security.onActivity = { lastRequest.set(System.nanoTime()) }

    val server = start(context, choosePort(settings))
    val port = runBlocking {
        withTimeout(BIND_TIMEOUT_MILLIS) { server.engine.resolvedConnectors().first().port }
    }
    val info = ServerInfo(ProcessHandle.current().pid(), port, BuildInfo.version, time.now().toString())
    files.write(info)
    logger.info("CycleTime ${info.version} is listening on ${settings.bindHost}:$port, data in ${settings.home}")
    if (settings.mode == RunMode.LOCAL) logger.info("Access token: ${settings.home.tokenFile}")

    val stopped = CountDownLatch(1)
    val stopping = AtomicBoolean()
    Runtime.getRuntime().addShutdownHook(
        thread(start = false, name = "cycletime-shutdown") {
            if (stopping.compareAndSet(false, true)) {
                Files.deleteIfExists(settings.home.serverFile)
                server.stop(STOP_GRACE_MILLIS, STOP_TIMEOUT_MILLIS)
                stopped.countDown()
            }
        }
    )

    if (settings.idleMinutes > 0) {
        val limit = settings.idleMinutes * 60 * 1_000_000_000
        thread(isDaemon = true, name = "cycletime-idle") {
            while (System.nanoTime() - lastRequest.get() < limit) Thread.sleep(minOf(limit / 1_000_000, 15_000))
            logger.info("No requests for ${settings.idleMinutes} minutes; stopping.")
            exitProcess(0)
        }
    }

    stopped.await()
    return 0
}

private fun start(context: ServerContext, port: Int): EmbeddedServer<*, *> {
    val server = embeddedServer(CIO, port = port, host = context.settings.bindHost) { module(context) }
    server.start(wait = false)
    return server
}

/** The configured port; else the usual one, else any free one. */
private fun choosePort(settings: RuntimeSettings): Int {
    settings.port?.let { wanted ->
        check(wanted == 0 || isFree(settings.bindHost, wanted)) { "Port $wanted is already in use" }
        return wanted
    }
    val usual = settings.defaultPort
    return when {
        isFree(settings.bindHost, usual) -> usual
        // A team server's address is written into clients, so it must not move by itself.
        settings.mode == RunMode.TEAM -> error("Port $usual is already in use")
        else -> 0
    }
}

private fun isFree(host: String, port: Int): Boolean = try {
    ServerSocket(port, 1, InetAddress.getByName(host)).close()
    true
} catch (_: IOException) {
    false
}
