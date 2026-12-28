package io.spiralhouse.cycletime.integration.tasks

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.spiralhouse.cycletime.domain.services.MockTimeProvider
import io.spiralhouse.cycletime.infrastructure.database.DatabaseConfig
import io.spiralhouse.cycletime.infrastructure.database.DefaultDatabaseProvider
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedIssueRepository
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedProjectRepository
import kotlinx.datetime.Instant
import java.nio.file.Files
import java.nio.file.Path

/**
 * `upgrade/old-535895e.mv.db` was written by the released program before migrations existed
 * (commit 535895e): two projects, an epic with a story and two subtasks, one deleted story and
 * one "depends" link. The content is made up.
 */
class UpgradeFromReleaseTest : StringSpec({
    "a database written by the previous release is upgraded without losing anything" {
        val folder = Files.createTempDirectory("upgrade")
        try {
            val file = folder.resolve("cycletime.mv.db")
            requireNotNull(javaClass.getResourceAsStream("/upgrade/old-535895e.mv.db")).use { Files.copy(it, file) }

            // Opened twice: the second start must change nothing
            val first = readAfterOpening(folder)
            val second = readAfterOpening(folder)
            second shouldBe first

            Files.list(folder.resolve("backups")).use { it.count() } shouldBe 1L
        } finally {
            folder.toFile().deleteRecursively()
        }
    }
})

/** Opens the database the way the program does, checks it, and returns what it holds. */
private suspend fun readAfterOpening(folder: Path): List<String> {
    val time = MockTimeProvider(Instant.parse("2027-01-01T00:00:00Z"))
    val provider = DefaultDatabaseProvider(
        DatabaseConfig(
            jdbcUrl = "jdbc:h2:file:${folder.resolve("cycletime")};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE",
            backupDirectory = folder.resolve("backups"),
            timeProvider = time
        )
    )
    try {
        val projects = ExposedProjectRepository(time, provider.getDatabase()).findAll()
        val repository = ExposedIssueRepository(time, provider.getDatabase())
        val live = repository.findAll()
        val deleted = repository.findDeleted()

        projects.map { it.name } shouldContainExactlyInAnyOrder listOf("Old App", "Other")
        projects.mapNotNull { it.key }.toSet().size shouldBe 2
        live.map { it.title }.filter { !it.startsWith("Epic") } shouldContainExactlyInAnyOrder
            listOf("Story one", "Sub A", "Sub B")
        live.mapNotNull { it.number } shouldContainExactlyInAnyOrder listOf(1, 2, 3, 4)
        deleted.single().title shouldBe "Deleted one"
        deleted.single().number shouldBe 1

        val byTitle = live.associateBy { it.title }
        val epic = live.single { it.title.startsWith("Epic") }
        epic.title shouldContain "\"quoted\" <b>"
        byTitle.getValue("Story one").parentId shouldBe epic.id
        byTitle.getValue("Sub A").parentId shouldBe byTitle.getValue("Story one").id
        byTitle.getValue("Sub B").blockedBy.toList() shouldBe listOf(byTitle.getValue("Sub A").id)
        projects.forEach { it.key.shouldNotBeNull() }

        return projects.map { "${it.key} ${it.name}" }.sorted() +
            (live + deleted).map { "${it.id.value} ${it.number} ${it.status} ${it.blockedBy}" }.sorted()
    } finally {
        provider.close()
    }
}
