package io.spiralhouse.cycletime.integration.database

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.spiralhouse.cycletime.cli.legacyDatabaseNotice
import io.spiralhouse.cycletime.cli.rememberImported
import io.spiralhouse.cycletime.infrastructure.config.DataHome
import java.nio.file.Files

/** A database that an earlier release left in a project folder is pointed out until it is imported. */
class LegacyDatabaseTest : StringSpec({
    "an old database in the folder is named with the command that imports it" {
        val home = DataHome(Files.createTempDirectory("legacy-home"))
        val folder = Files.createTempDirectory("legacy-project")
        legacyDatabaseNotice(folder, home) shouldBe null

        val old = Files.writeString(folder.resolve("cycletime.mv.db"), "old")

        legacyDatabaseNotice(folder, home)!! shouldContain "cycletime restore \"$old\""
        rememberImported(home, old)
        legacyDatabaseNotice(folder, home) shouldBe null
    }

    "the database in use is not called old" {
        val home = DataHome(Files.createTempDirectory("legacy-own"))
        Files.createDirectories(home.data)
        Files.writeString(home.database, "current")

        legacyDatabaseNotice(home.data, home) shouldBe null
    }
})
