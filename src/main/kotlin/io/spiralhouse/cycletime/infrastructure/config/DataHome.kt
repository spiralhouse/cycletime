package io.spiralhouse.cycletime.infrastructure.config

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions

/**
 * Where everything one user owns lives: `CYCLETIME_HOME`, by default `~/.cycletime`.
 * Nothing here depends on the folder the program was started from.
 */
class DataHome(val root: Path) {
    val data: Path = root.resolve("data")
    val database: Path = data.resolve("cycletime.mv.db")
    val tokenFile: Path = root.resolve("token")
    val sessionSecretFile: Path = root.resolve("session-secret")
    val serverFile: Path = root.resolve("server.json")
    val serverLock: Path = root.resolve("server.lock")
    val startLock: Path = root.resolve("start.lock")
    val startError: Path = root.resolve("logs").resolve("last-start-error.txt")
    val logs: Path = root.resolve("logs")
    val backups: Path = root.resolve("backups")

    /** Creates the directories, readable by their owner only. */
    fun prepare(): DataHome {
        listOf(root, data, logs, backups).forEach { createPrivateDirectory(it) }
        return this
    }

    override fun toString(): String = root.toString()

    companion object {
        fun resolve(
            env: Map<String, String> = System.getenv(),
            userHome: String = (System.getenv("HOME")?.takeIf { it.isNotBlank() } ?: System.getProperty("user.home"))
        ): DataHome {
            val configured = System.getProperty("cycletime.home") ?: env["CYCLETIME_HOME"]
            // A relative value is taken from the user's home, never from the current folder.
            val root = if (configured.isNullOrBlank()) {
                Paths.get(userHome, ".cycletime")
            } else {
                Paths.get(userHome).resolve(configured)
            }
            return DataHome(root.toAbsolutePath().normalize())
        }
    }
}

private val posix = "posix" in FileSystems.getDefault().supportedFileAttributeViews()

fun createPrivateDirectory(directory: Path) {
    Files.createDirectories(directory)
    if (posix) {
        try {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"))
        } catch (_: IOException) {
            // A mounted volume may belong to someone else; the files inside are still 0600.
        }
    }
}

/** Replaces [file] in one step with [content], readable by its owner only. */
fun writePrivateFile(file: Path, content: String) {
    val directory = file.toAbsolutePath().parent
    val attributes = if (posix) {
        arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
    } else {
        emptyArray()
    }
    val temporary = Files.createTempFile(directory, ".${file.fileName}", ".tmp", *attributes)
    try {
        Files.write(temporary, content.toByteArray(StandardCharsets.UTF_8))
        try {
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING)
        }
    } finally {
        Files.deleteIfExists(temporary)
    }
}
