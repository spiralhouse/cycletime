package io.spiralhouse.cycletime.cli

import io.spiralhouse.cycletime.cli.bridge.LoopbackHttp
import io.spiralhouse.cycletime.domain.services.SystemTimeProvider
import io.spiralhouse.cycletime.infrastructure.auth.LocalSecrets
import io.spiralhouse.cycletime.infrastructure.config.DataHome
import io.spiralhouse.cycletime.infrastructure.database.BackupKind
import io.spiralhouse.cycletime.infrastructure.database.DatabaseBackups
import io.spiralhouse.cycletime.infrastructure.database.MigrationRunner
import io.spiralhouse.cycletime.infrastructure.database.newestBackup
import io.spiralhouse.cycletime.infrastructure.database.rootReason
import org.h2.jdbcx.JdbcDataSource
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.transactions.TransactionManager
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

private const val BACKUP_TIMEOUT_MILLIS = 300_000

/** `IFEXISTS`: a mistyped path must be an error, not a new empty database. */
private fun open(databaseFile: Path): JdbcDataSource = JdbcDataSource().apply {
    val path = databaseFile.toAbsolutePath().toString().removeSuffix(".mv.db")
    require(';' !in path) { "A database path must not contain ';': $path" }
    setURL("jdbc:h2:file:$path;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;IFEXISTS=TRUE")
}

fun backup(home: DataHome, target: String?): Int {
    val file = target?.let { Paths.get(it).toAbsolutePath().normalize() }
    if (file != null && Files.exists(file)) {
        System.err.println("$file already exists; choose another name.")
        return EXIT_ERROR
    }
    val server = ServerFiles(home).running()
    val written = if (server != null) {
        val token = LocalSecrets.read(home.tokenFile) ?: error("No access token at ${home.tokenFile}")
        val reply = LoopbackHttp.post(
            server.port, "/api/admin/backup", mapOf("Authorization" to "Bearer $token"),
            file?.toString().orEmpty(), BACKUP_TIMEOUT_MILLIS
        )
        check(reply.status == 200) { "The server could not back up: ${reply.body}" }
        reply.body
    } else {
        val lock = ServerLock.tryAcquire(home) ?: error("The server is starting. Try again in a moment.")
        lock.use {
            check(Files.exists(home.database)) { "There is no data yet in $home" }
            val source = open(home.database)
            if (file == null) {
                DatabaseBackups(home.backups, SystemTimeProvider()).create(source, BackupKind.MANUAL).toString()
            } else {
                DatabaseBackups.write(source, file)
                file.toString()
            }
        }
    }
    println("Backup written to $written")
    return 0
}

private data class Contents(val projects: Int, val issues: Int)

/** Opens a copy, refuses it if it is not ours or is too new, and brings it up to date. */
private fun checkAndUpgrade(copy: Path): Contents {
    val source = open(copy)
    fun count(table: String): Int = source.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT COUNT(*) FROM $table").use { it.next(); it.getInt(1) }
        }
    }
    val contents = try {
        Contents(count("projects"), count("issues"))
    } catch (e: java.sql.SQLException) {
        throw IllegalStateException("it is not a readable CycleTime database (${rootReason(e)})")
    }
    val database = Database.connect(source)
    try {
        MigrationRunner(database).migrate()
    } finally {
        TransactionManager.closeAndUnregister(database)
    }
    return contents
}

private fun isZip(file: Path): Boolean = Files.newInputStream(file).use {
    it.read() == 'P'.code && it.read() == 'K'.code
}

/** H2 locks a database file it has open; copying one then could give half a write. */
private fun inUse(file: Path): Boolean = FileChannel.open(file, StandardOpenOption.READ).use {
    val lock = it.tryLock(0, Long.MAX_VALUE, true)
    lock?.release()
    lock == null
}

private fun deleteTree(directory: Path) {
    Files.walk(directory).use { paths ->
        paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
    }
}

fun restore(
    home: DataHome,
    args: List<String>,
    freeSpace: (Path) -> Long = { Files.getFileStore(it).usableSpace }
): Int {
    val name = args.firstOrNull { !it.startsWith("--") }
    if (name == null) {
        System.err.println("Usage: cycletime restore <backup.zip | cycletime.mv.db> [--stop]")
        return EXIT_USAGE
    }
    val source = Paths.get(name).toAbsolutePath().normalize()
    if (!Files.isRegularFile(source)) {
        System.err.println("No such file: $source")
        return EXIT_ERROR
    }
    System.setProperty("CYCLETIME_CONSOLE_LEVEL", "WARN")
    val files = ServerFiles(home)
    val running = files.running()
    if (running != null || files.isLocked()) {
        if (running == null || "--stop" !in args) {
            System.err.println("CycleTime is running. Run `cycletime stop` first, or add --stop.")
            return EXIT_ERROR
        }
        check(stopServer(files, running)) { "The server (process ${running.pid}) did not stop" }
    }
    val lock = ServerLock.tryAcquire(home) ?: error("The server started again. Stop it and retry.")
    return try {
        // Half of what is free, so that room is left to keep the present data and copy this in.
        lock.use { swapIn(home, source, unpackLimit = freeSpace(home.root) / 2) }
        0
    } catch (e: Exception) {
        val newest = newestBackup(home.backups)
        System.err.println(
            "Cannot restore from $source: ${rootReason(e)}\n" +
                "Your data was not changed. Database file: ${home.database}\n" +
                if (newest != null) {
                    "Newest backup: $newest\nTo restore it, run:\n  cycletime restore \"$newest\""
                } else {
                    "There is no backup in ${home.backups}."
                }
        )
        EXIT_ERROR
    }
}

private fun swapIn(home: DataHome, source: Path, unpackLimit: Long) {
    val staging = Files.createTempDirectory(home.root, "restore")
    try {
        val staged = staging.resolve("cycletime.mv.db")
        val fromZip = isZip(source)
        if (fromZip) {
            DatabaseBackups.extract(source, staged, unpackLimit)
        } else {
            check(!inUse(source)) { "$source is in use. Stop the program that has it open first." }
            Files.copy(source, staged, StandardCopyOption.COPY_ATTRIBUTES)
        }
        val contents = checkAndUpgrade(staged)

        if (Files.exists(home.database)) {
            println("The present data was saved to ${saveCurrent(home)}")
        }
        DatabaseBackups.replace(home.database, staged)
        if (!fromZip) rememberImported(home, source)
        println("Restored ${contents.projects} projects and ${contents.issues} issues from $source")
    } finally {
        deleteTree(staging)
    }
}

private fun saveCurrent(home: DataHome): Path {
    val backups = DatabaseBackups(home.backups, SystemTimeProvider())
    return try {
        backups.create(open(home.database), BackupKind.PRE_RESTORE)
    } catch (e: java.sql.SQLException) {
        // Damaged data is still data: keep the file as it is.
        System.err.println("The present database cannot be read (${e.message}); keeping a copy of the file.")
        Files.createTempFile(home.backups, "cycletime-damaged-", ".mv.db").also {
            Files.copy(home.database, it, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

