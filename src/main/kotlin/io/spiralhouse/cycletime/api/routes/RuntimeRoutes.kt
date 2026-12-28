package io.spiralhouse.cycletime.api.routes

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.spiralhouse.cycletime.agentSessionHooks
import io.spiralhouse.cycletime.application.context.currentRequestContext
import io.spiralhouse.cycletime.infrastructure.auth.signedIn
import io.spiralhouse.cycletime.infrastructure.database.BackupKind
import io.spiralhouse.cycletime.infrastructure.database.DatabaseBackups
import io.spiralhouse.cycletime.infrastructure.presence.clientPresence
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.nio.file.Paths
import javax.sql.DataSource

private val logger = LoggerFactory.getLogger("io.spiralhouse.cycletime.api.routes.RuntimeRoutes")

/** What the `cycletime` command asks of a running server. All need a sign-in, like all of /api. */
fun Application.configureRuntimeRoutes(backups: DatabaseBackups, dataSource: DataSource) {
    routing {
        get("/api/context") {
            val summary = this@configureRuntimeRoutes.agentSessionHooks?.workspaceSummary()
            if (summary == null) {
                call.respond(HttpStatusCode.NoContent)
            } else {
                call.respondText(summary.lines().take(2).joinToString("\n"), ContentType.Text.Plain)
            }
        }
        post("/api/session/release") {
            currentRequestContext()?.clientSession?.let {
                this@configureRuntimeRoutes.agentSessionHooks?.release(it)
                this@configureRuntimeRoutes.clientPresence?.forget(it)
            }
            call.respond(HttpStatusCode.NoContent)
        }
        // Only the server can copy its database while it is open. The body is the target file.
        post("/api/admin/backup") {
            if (call.signedIn?.isLocalOwner != true) {
                return@post call.respond(HttpStatusCode.Forbidden)
            }
            val target = call.receiveText().trim()
            try {
                val file = withContext(Dispatchers.IO) {
                    if (target.isEmpty()) {
                        backups.create(dataSource, BackupKind.MANUAL)
                    } else {
                        val path = Paths.get(target)
                        require(path.isAbsolute) { "The backup path must be absolute" }
                        require(!path.toFile().exists()) { "$path already exists" }
                        DatabaseBackups.write(dataSource, path)
                        path
                    }
                }
                call.respondText(file.toString(), ContentType.Text.Plain)
            } catch (e: IllegalArgumentException) {
                // Our own refusals of the path, which already say what is wrong.
                call.respondText(e.message ?: "Not a usable path", status = HttpStatusCode.BadRequest)
            } catch (e: Exception) {
                logger.error("Backup failed", e)
                call.respondText(
                    "CycleTime could not write the backup${if (target.isEmpty()) "" else " to $target"}. " +
                        "Check that the folder exists, is writable and has free space. " +
                        "The cause is in CycleTime's log (logs/cycletime.log in its data folder).",
                    status = HttpStatusCode.InternalServerError
                )
            }
        }
    }
}
