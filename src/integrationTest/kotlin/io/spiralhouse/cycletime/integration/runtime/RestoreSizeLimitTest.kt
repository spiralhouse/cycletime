package io.spiralhouse.cycletime.integration.runtime

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.spiralhouse.cycletime.cli.restore
import io.spiralhouse.cycletime.infrastructure.config.DataHome
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private const val MEGABYTE = 1_048_576

/** A backup is unpacked only as far as the disk can take it: a small zip can hold a huge file. */
class RestoreSizeLimitTest : StringSpec({
    fun zipOfZeros(file: Path, megabytes: Int): Path {
        ZipOutputStream(Files.newOutputStream(file)).use { zip ->
            zip.putNextEntry(ZipEntry("cycletime.mv.db"))
            val block = ByteArray(MEGABYTE)
            repeat(megabytes) { zip.write(block) }
        }
        return file
    }

    fun errors(block: () -> Unit): String {
        val previous = System.err
        val captured = ByteArrayOutputStream()
        System.setErr(PrintStream(captured, true))
        try {
            block()
        } finally {
            System.setErr(previous)
        }
        return captured.toString()
    }

    "a zip that unpacks to more than half the free space is refused and nothing is left behind" {
        val home = DataHome(Files.createTempDirectory("restore-limit"))
        Files.createDirectories(home.database.parent)
        Files.writeString(home.database, "the present data")
        val bomb = zipOfZeros(home.root.resolve("bomb.zip"), megabytes = 40)

        var exit = 0
        val said = errors { exit = restore(home, listOf(bomb.toString())) { 20L * MEGABYTE } }

        exit shouldNotBe 0
        said shouldContain "more than 10 MB, half of the free disk space"
        said shouldContain "Your data was not changed"
        Files.readString(home.database) shouldBe "the present data"
        Files.walk(home.root).use { paths ->
            paths.filter { Files.isRegularFile(it) && it != bomb && Files.size(it) >= MEGABYTE }.toList()
        } shouldBe emptyList()
        Files.list(home.root).use { files -> files.map { it.fileName.toString() }.toList() }
            .filter { it.startsWith("restore") } shouldBe emptyList()
    }
})
