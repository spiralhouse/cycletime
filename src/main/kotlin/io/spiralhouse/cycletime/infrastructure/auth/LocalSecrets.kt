package io.spiralhouse.cycletime.infrastructure.auth

import io.spiralhouse.cycletime.infrastructure.config.DataHome
import io.spiralhouse.cycletime.infrastructure.config.writePrivateFile
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom

/** The secrets a local installation generates for itself. None has a built-in value. */
object LocalSecrets {
    private const val BYTES = 32

    fun randomHex(bytes: Int = BYTES): String {
        val random = ByteArray(bytes)
        SecureRandom().nextBytes(random)
        return random.joinToString("") { "%02x".format(it) }
    }

    fun read(file: Path): String? = try {
        Files.readString(file).trim().takeIf { it.length >= BYTES }
    } catch (_: NoSuchFileException) {
        null
    }

    /**
     * Reads the secret in [file], creating it first if needed. Call only while holding the
     * server lock, so that two processes cannot each invent one.
     */
    fun readOrCreate(file: Path): String {
        val existing = read(file)
        if (existing != null) {
            // A copy or an editor may have widened the permissions.
            runCatching { Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------")) }
            return existing
        }
        val secret = randomHex()
        writePrivateFile(file, secret + "\n")
        return secret
    }

    fun token(home: DataHome): String = readOrCreate(home.tokenFile)

    fun sessionSecret(home: DataHome): String = readOrCreate(home.sessionSecretFile)
}
