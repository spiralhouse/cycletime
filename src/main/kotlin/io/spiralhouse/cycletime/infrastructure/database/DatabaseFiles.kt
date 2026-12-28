package io.spiralhouse.cycletime.infrastructure.database

import io.spiralhouse.cycletime.domain.services.TimeProvider
import io.spiralhouse.cycletime.infrastructure.config.createPrivateDirectory
import java.io.InputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.zip.ZipInputStream
import javax.sql.DataSource

private const val BYTES_PER_MB = 1_048_576

/** Why a backup was taken. Automatic kinds keep the newest [keep] and delete older ones. */
enum class BackupKind(val label: String, val keep: Int?) {
    DAILY("daily", 7),
    PRE_MIGRATION("pre-migration", 7),
    PRE_RESTORE("pre-restore", 7),
    MANUAL("manual", null)
}

/** Copies of the whole database, taken while it is in use (H2 `BACKUP TO`). */
class DatabaseBackups(
    private val directory: Path,
    private val timeProvider: TimeProvider
) {
    fun create(dataSource: DataSource, kind: BackupKind): Path {
        createPrivateDirectory(directory)
        val stamp = STAMP.format(
            java.time.Instant.ofEpochMilli(timeProvider.now().toEpochMilliseconds())
        )
        var file = directory.resolve("cycletime-${kind.label}-$stamp.zip")
        var copy = 1
        while (Files.exists(file)) file = directory.resolve("cycletime-${kind.label}-$stamp-${++copy}.zip")
        write(dataSource, file)
        kind.keep?.let { keep -> list(kind).dropLast(keep).forEach { Files.deleteIfExists(it) } }
        return file
    }

    /** Backups of one kind, oldest first. */
    fun list(kind: BackupKind): List<Path> {
        if (!Files.isDirectory(directory)) return emptyList()
        val name = Regex("cycletime-${kind.label}-\\d{8}-\\d{9}(-\\d+)?\\.zip")
        return Files.list(directory).use { files ->
            files.filter { name.matches(it.fileName.toString()) }.toList()
        }.sortedBy { Files.getLastModifiedTime(it).toMillis().toString() + it.fileName }
            .sortedBy { it.fileName.toString().substringAfter(kind.label).take(STAMP_LENGTH) }
    }

    /** Takes the daily backup if the newest one is at least a day old. */
    fun createDailyIfDue(dataSource: DataSource): Path? {
        val newest = list(BackupKind.DAILY).lastOrNull()
        val age = newest?.let {
            timeProvider.now().toEpochMilliseconds() - Files.getLastModifiedTime(it).toMillis()
        }
        return if (age == null || age >= DAY_MILLIS) create(dataSource, BackupKind.DAILY) else null
    }

    companion object {
        private val STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmssSSS").withZone(ZoneOffset.UTC)
        private const val STAMP_LENGTH = 19
        private const val DAY_MILLIS = 24L * 60 * 60 * 1000

        fun write(dataSource: DataSource, file: Path) {
            // Under another name until it is complete, so a half-written one is never listed or restored.
            val partial = file.resolveSibling("${file.fileName}.partial")
            val target = partial.toAbsolutePath().toString()
            require('\'' !in target) { "A backup path must not contain a quote: $target" }
            dataSource.connection.use { connection ->
                connection.autoCommit = true
                connection.createStatement().use { it.execute("BACKUP TO '$target'") }
            }
            runCatching { Files.setPosixFilePermissions(partial, PosixFilePermissions.fromString("rw-------")) }
            Files.move(partial, file, StandardCopyOption.ATOMIC_MOVE)
        }

        /**
         * Writes the database held in the backup [zip] to [target], and gives up, leaving no
         * file, once it is more than [limit] bytes: a small zip can hold a huge file.
         */
        fun extract(zip: Path, target: Path, limit: Long) {
            ZipInputStream(Files.newInputStream(zip)).use { entries ->
                var entry = entries.nextEntry
                while (entry != null && !entry.name.endsWith(".mv.db")) entry = entries.nextEntry
                requireNotNull(entry) { "$zip is not a CycleTime backup: it holds no database" }
                copyAtMost(entries, target, limit)
            }
        }

        private fun copyAtMost(source: InputStream, target: Path, limit: Long) {
            var complete = false
            try {
                Files.newOutputStream(target).use { out ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var written = 0L
                    while (true) {
                        val read = source.read(buffer)
                        if (read < 0) break
                        written += read
                        check(written <= limit) {
                            "the database in it unpacks to more than ${limit / BYTES_PER_MB} MB, " +
                                "half of the free disk space. Free some space and try again"
                        }
                        out.write(buffer, 0, read)
                    }
                }
                complete = true
            } finally {
                if (!complete) Files.deleteIfExists(target)
            }
        }

        /** Replaces [database] with [source] in one step. The database must be closed. */
        fun replace(database: Path, source: Path) {
            val staged = database.resolveSibling("${database.fileName}.new")
            try {
                Files.copy(source, staged, StandardCopyOption.REPLACE_EXISTING)
                Files.move(staged, database, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: FileAlreadyExistsException) {
                throw IllegalStateException("Could not replace $database", e)
            } finally {
                Files.deleteIfExists(staged)
            }
        }
    }
}
