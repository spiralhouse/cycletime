package io.spiralhouse.cycletime.integration.database

import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.spiralhouse.cycletime.cli.ServerFiles
import io.spiralhouse.cycletime.cli.ServerInfo
import io.spiralhouse.cycletime.cli.ServerLock
import io.spiralhouse.cycletime.cli.backup
import io.spiralhouse.cycletime.cli.legacyDatabaseNotice
import io.spiralhouse.cycletime.cli.restore
import io.spiralhouse.cycletime.infrastructure.config.DataHome
import io.spiralhouse.cycletime.infrastructure.database.DatabaseConfig
import io.spiralhouse.cycletime.infrastructure.database.DefaultDatabaseProvider
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager

private class Ran(val exit: Int, val out: String, val err: String)

/** Runs a command in this process and keeps what it printed. */
private fun capture(command: () -> Int): Ran {
    val out = ByteArrayOutputStream()
    val err = ByteArrayOutputStream()
    val previous = System.out to System.err
    System.setOut(PrintStream(out, true))
    System.setErr(PrintStream(err, true))
    try {
        return Ran(command(), out.toString(), err.toString())
    } finally {
        System.setOut(previous.first)
        System.setErr(previous.second)
    }
}

private fun url(file: Path) =
    "jdbc:h2:file:${file.toString().removeSuffix(".mv.db")};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE"

private fun sql(file: Path, statement: String): Int = DriverManager.getConnection(url(file)).use { connection ->
    connection.createStatement().use {
        if (!it.execute(statement)) return@use it.updateCount
        it.resultSet.use { rows -> rows.next(); rows.getInt(1) }
    }
}

private fun addProject(file: Path, name: String) = sql(
    file,
    "INSERT INTO projects (id, name, created_at, updated_at) " +
        "VALUES ('${java.util.UUID.randomUUID()}', '$name', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)"
)

private fun projects(file: Path) = sql(file, "SELECT COUNT(*) FROM projects")

/** A data folder with one project in it, and no server. */
private fun home(): DataHome {
    val home = DataHome(Files.createTempDirectory("backup-commands"))
    home.prepare()
    DefaultDatabaseProvider(DatabaseConfig(jdbcUrl = url(home.database))).close()
    addProject(home.database, "Kept")
    return home
}

/** `cycletime backup` and `cycletime restore`, with and without a server holding the data. */
class BackupCommandsTest : StringSpec({
    "a backup taken now brings the data back later, and what it replaces is kept" {
        val home = home()
        val file = home.root.resolve("mine.zip")
        capture { backup(home, file.toString()) }.out shouldContain "Backup written to $file"
        addProject(home.database, "Added later")

        val restored = capture { restore(home, listOf(file.toString())) }

        restored.exit shouldBe 0
        restored.out shouldContain "The present data was saved to"
        restored.out shouldContain "Restored 1 projects and 0 issues"
        projects(home.database) shouldBe 1
        Files.list(home.backups).use { files ->
            files.filter { "pre-restore" in it.fileName.toString() }.count()
        } shouldBe 1L
    }

    "a backup without a name goes to the backups folder, and no file is overwritten" {
        val home = home()
        capture { backup(home, null) }.out shouldContain home.backups.resolve("cycletime-manual-").toString()

        val taken = Files.writeString(home.root.resolve("taken.zip"), "something else")
        val refused = capture { backup(home, taken.toString()) }

        refused.exit shouldNotBe 0
        refused.err shouldContain "already exists"
        Files.readString(taken) shouldBe "something else"
    }

    "there is nothing to back up before there is data" {
        val home = DataHome(Files.createTempDirectory("no-data"))
        shouldThrow<IllegalStateException> { backup(home, null) }.message!! shouldContain "no data yet"
    }

    "while a server holds the data, it is asked to make the backup, and restore waits" {
        val home = home()
        var asked: Pair<String?, String>? = null
        var status = 200
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/admin/backup") { exchange ->
            asked = exchange.requestHeaders.getFirst("Authorization") to
                exchange.requestBody.readBytes().decodeToString()
            val body = if (status == 200) "/written/by/the/server.zip" else "disk full"
            exchange.sendResponseHeaders(status, body.length.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        server.start()
        try {
            ServerLock.tryAcquire(home)!!.use {
                ServerFiles(home).write(ServerInfo(1, server.address.port, "test", "now"))
                shouldThrow<IllegalStateException> { backup(home, null) }.message!! shouldContain "No access token"

                Files.writeString(home.tokenFile, "t".repeat(64))
                capture { backup(home, null) }.out shouldContain "Backup written to /written/by/the/server.zip"
                asked shouldBe ("Bearer ${"t".repeat(64)}" to "")

                status = 500
                shouldThrow<IllegalStateException> { backup(home, null) }.message!! shouldContain "disk full"

                val refused = capture { restore(home, listOf(Files.createTempFile("any", ".zip").toString())) }
                refused.exit shouldNotBe 0
                refused.err shouldContain "Run `cycletime stop` first"
            }
        } finally {
            server.stop(0)
        }
        projects(home.database) shouldBe 1
    }

    "restore says how it is used and what it cannot find" {
        val home = home()
        capture { restore(home, emptyList()) }.err shouldContain "Usage: cycletime restore"
        capture { restore(home, listOf("/no/such.zip")) }.err shouldContain "No such file"
    }

    "a file that is no backup changes nothing and names the backup that would work" {
        val home = home()
        capture { backup(home, null) }
        val junk = Files.writeString(home.root.resolve("junk.bin"), "junk")

        val refused = capture { restore(home, listOf(junk.toString())) }

        refused.exit shouldNotBe 0
        refused.err shouldContain "Your data was not changed"
        refused.err shouldContain "Newest backup:"
        projects(home.database) shouldBe 1
    }

    "an old database from a project folder is imported and then no longer pointed out" {
        val home = DataHome(Files.createTempDirectory("import-home"))
        val folder = Files.createTempDirectory("import-project")
        val old = folder.resolve("cycletime.mv.db")
        requireNotNull(javaClass.getResourceAsStream("/upgrade/old-535895e.mv.db")).use { Files.copy(it, old) }

        val imported = capture { restore(home, listOf(old.toString())) }

        imported.exit shouldBe 0
        imported.out shouldContain "Restored 2 projects"
        projects(home.database) shouldBe 2
        legacyDatabaseNotice(folder, home) shouldBe null
    }

    "a damaged present database is still kept when a backup replaces it" {
        val home = home()
        val file = home.root.resolve("good.zip")
        capture { backup(home, file.toString()) }
        Files.writeString(home.database, "damaged beyond reading")

        val restored = capture { restore(home, listOf(file.toString())) }

        restored.exit shouldBe 0
        restored.err shouldContain "cannot be read"
        val kept = Files.list(home.backups).use { files ->
            files.filter { it.fileName.toString().startsWith("cycletime-damaged-") }.toList()
        }.single()
        Files.readString(kept) shouldBe "damaged beyond reading"
        projects(home.database) shouldBe 1
    }
})
