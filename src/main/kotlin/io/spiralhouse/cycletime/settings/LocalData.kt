package io.spiralhouse.cycletime.settings

import io.ktor.server.application.Application
import io.ktor.util.AttributeKey
import io.spiralhouse.cycletime.infrastructure.database.BackupKind
import io.spiralhouse.cycletime.infrastructure.database.DatabaseBackups
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import javax.sql.DataSource

class BackupFile(val path: Path, val kind: BackupKind, val bytes: Long, val takenAtMillis: Long)

/** The user's own data folder, in local mode. [database] is null when it is not a file. */
class LocalData(
    val folder: Path,
    val database: Path?,
    val backupFolder: Path,
    private val backups: DatabaseBackups,
    private val dataSource: DataSource
) {
    suspend fun databaseBytes(): Long? = withContext(Dispatchers.IO) {
        database?.takeIf { Files.exists(it) }?.let { Files.size(it) }
    }

    /** Newest first. */
    suspend fun backups(): List<BackupFile> = withContext(Dispatchers.IO) {
        BackupKind.entries.flatMap { kind ->
            backups.list(kind).map { BackupFile(it, kind, Files.size(it), Files.getLastModifiedTime(it).toMillis()) }
        }.sortedByDescending { it.takenAtMillis }
    }

    suspend fun backUp(): Path = withContext(Dispatchers.IO) { backups.create(dataSource, BackupKind.MANUAL) }
}

private val LocalDataKey = AttributeKey<LocalData>("cycletime.local-data")

/** Null in team mode, where people have no access to the server's files. */
var Application.localData: LocalData?
    get() = attributes.getOrNull(LocalDataKey)
    set(value) {
        if (value == null) attributes.remove(LocalDataKey) else attributes.put(LocalDataKey, value)
    }
