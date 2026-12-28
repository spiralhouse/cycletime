package io.spiralhouse.cycletime.sync.secret

import io.spiralhouse.cycletime.infrastructure.config.createPrivateDirectory
import io.spiralhouse.cycletime.infrastructure.config.writePrivateFile
import io.spiralhouse.cycletime.sync.port.SecretStore
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private const val KEY_BYTES = 32
private const val NONCE_BYTES = 12
private const val TAG_BITS = 128
private val NAME = Regex("[a-z0-9][a-z0-9-]{0,127}")

/**
 * Secrets as AES-256-GCM files under [directory], one per name, with the key in a file beside
 * them that only the owner can read. Files rather than database rows, so the command line can
 * store a key while the server holds the database.
 */
class EncryptedFileSecretStore(private val directory: Path) : SecretStore {
    private val random = SecureRandom()

    private fun file(name: String): Path {
        require(NAME.matches(name)) { "Not a secret name: $name" }
        return directory.resolve("$name.secret")
    }

    private fun key(): SecretKeySpec {
        val path = directory.resolve("key")
        if (!Files.exists(path)) createKey(path)
        return SecretKeySpec(Base64.getDecoder().decode(Files.readString(path).trim()), "AES")
    }

    private fun createKey(path: Path) {
        createPrivateDirectory(directory)
        val fresh = ByteArray(KEY_BYTES).also(random::nextBytes)
        // Written in full elsewhere, then linked into place, which fails if another process won.
        val temporary = directory.resolve("key.${ProcessHandle.current().pid()}.${System.nanoTime()}")
        writePrivateFile(temporary, Base64.getEncoder().encodeToString(fresh))
        try {
            Files.createLink(path, temporary)
        } catch (_: FileAlreadyExistsException) {
            // The other process's key is the key.
        } catch (_: UnsupportedOperationException) {
            Files.move(temporary, path)
        } finally {
            Files.deleteIfExists(temporary)
        }
        if (path.fileSystem.supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"))
        }
    }

    private fun cipher(mode: Int, key: SecretKeySpec, nonce: ByteArray, name: String) =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(TAG_BITS, nonce))
            // Bound to the name, so one secret's file cannot stand in for another's.
            updateAAD(name.toByteArray())
        }

    override fun get(name: String): String? {
        val path = file(name)
        if (!Files.exists(path)) return null
        val bytes = Base64.getDecoder().decode(Files.readString(path).trim())
        val nonce = bytes.copyOfRange(0, NONCE_BYTES)
        val plain = cipher(Cipher.DECRYPT_MODE, key(), nonce, name)
            .doFinal(bytes, NONCE_BYTES, bytes.size - NONCE_BYTES)
        return String(plain, Charsets.UTF_8)
    }

    override fun put(name: String, value: String) {
        val path = file(name)
        createPrivateDirectory(directory)
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val sealed = cipher(Cipher.ENCRYPT_MODE, key(), nonce, name).doFinal(value.toByteArray())
        writePrivateFile(path, Base64.getEncoder().encodeToString(nonce + sealed))
    }

    override fun delete(name: String) {
        Files.deleteIfExists(file(name))
    }
}
