package io.spiralhouse.cycletime.cli

import io.spiralhouse.cycletime.infrastructure.config.DataHome
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/** Before version 0.x the database was `./cycletime.mv.db` in whatever folder started the server. */
private fun importedList(home: DataHome): Path = home.root.resolve("imported")

fun rememberImported(home: DataHome, source: Path) {
    Files.writeString(
        importedList(home),
        source.toRealPath().toString() + "\n",
        StandardOpenOption.CREATE,
        StandardOpenOption.APPEND
    )
}

/** A sentence about an old database in [folder] that has not been imported, or null. */
fun legacyDatabaseNotice(folder: Path, home: DataHome): String? {
    val old = folder.resolve("cycletime.mv.db")
    if (!Files.isRegularFile(old) || old.toAbsolutePath().normalize() == home.database) return null
    val done = runCatching { Files.readAllLines(importedList(home)) }.getOrDefault(emptyList())
    if (old.toRealPath().toString() in done) return null
    return "An older CycleTime database is at $old. It is not being used. " +
        "To bring its projects in, run: cycletime restore \"$old\""
}
