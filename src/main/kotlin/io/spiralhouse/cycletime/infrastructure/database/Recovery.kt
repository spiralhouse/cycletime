package io.spiralhouse.cycletime.infrastructure.database

import java.nio.file.Files
import java.nio.file.Path
import java.sql.SQLException

/** The database cannot be used. The message is complete: it is shown to the person as it is. */
class UnusableDatabaseException(message: String, cause: Throwable) : IllegalStateException(message, cause)

private const val H2_ALREADY_OPEN = 90020

/** The most specific reason, on one line. */
fun rootReason(error: Throwable): String {
    val root = generateSequence(error) { it.cause }.last()
    val message = root.message?.lineSequence()?.first()?.trim().orEmpty()
    return if (message.isEmpty() || root is java.nio.file.FileSystemException) {
        "${root.javaClass.simpleName} $message".trim()
    } else {
        message
    }
}

fun newestBackup(backups: Path): Path? {
    if (!Files.isDirectory(backups)) return null
    return Files.list(backups).use { files ->
        files.filter { it.fileName.toString().endsWith(".zip") }.toList()
    }.maxByOrNull { Files.getLastModifiedTime(it) }
}

/** Where the newest backup is and the command that recovers from [database] being unreadable. */
fun recoveryAdvice(database: Path, backups: Path?): String {
    val newest = backups?.let(::newestBackup)
    return if (newest != null) {
        "Newest backup: $newest\nTo recover, run:\n  cycletime restore \"$newest\"\n" +
            "The present file is kept in $backups."
    } else {
        "There is no backup" + (backups?.let { " in $it" }.orEmpty()) + ".\n" +
            "To set the file aside and start with an empty database, run:\n" +
            "  mv \"$database\" \"$database.damaged\""
    }
}

/** What to tell the person when the database at [database] could not be opened. */
fun unusableDatabase(database: Path, backups: Path?, error: Exception): UnusableDatabaseException {
    val inUse = generateSequence<Throwable>(error) { it.cause }
        .any { it is SQLException && it.errorCode == H2_ALREADY_OPEN }
    val advice = if (inUse) {
        "Another program has the file open. Stop it, then try again."
    } else {
        recoveryAdvice(database, backups)
    }
    return UnusableDatabaseException(
        "CycleTime cannot open its database: ${rootReason(error)}\nDatabase file: $database\n$advice",
        error
    )
}
