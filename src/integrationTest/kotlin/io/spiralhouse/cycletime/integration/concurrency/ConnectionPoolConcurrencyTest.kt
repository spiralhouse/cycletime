package io.spiralhouse.cycletime.integration.concurrency

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.spiralhouse.cycletime.domain.entities.Project
import io.spiralhouse.cycletime.domain.services.MockTimeProvider
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedProjectRepository
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedUnitOfWork
import kotlinx.coroutines.delay

/** The program's own connection pool, ten connections, under more work than it has connections. */
class ConnectionPoolConcurrencyTest : StringSpec({
    val time = MockTimeProvider()
    lateinit var db: ProductDatabase
    lateinit var repository: ExposedProjectRepository

    beforeEach {
        db = ProductDatabase()
        repository = ExposedProjectRepository(time, db.database)
    }
    afterEach { db.close() }

    fun project(name: String) = Project.create(name, "pool test", time)

    "should handle connection pool exhaustion gracefully" {
        val unitOfWork = ExposedUnitOfWork(db.database)

        // Forty writers hold a connection a while; thirty of them have to wait for one
        atOnce(40) {
            unitOfWork.execute {
                repository.save(project("held $it"))
                delay(50)
            }
        }

        repository.findAll().size shouldBe 40
        db.connectionsInUse shouldBe 0
    }

    "should detect connection leaks under concurrent access" {
        val unitOfWork = ExposedUnitOfWork(db.database)

        // Also work that fails half way must give its connection back, and leave nothing behind
        val results = atOnce(100) {
            runCatching {
                unitOfWork.execute {
                    repository.save(project("maybe $it"))
                    check(it % 2 == 0) { "fails on purpose" }
                }
            }
        }

        results.count { it.isFailure } shouldBe 50
        repository.findAll().size shouldBe 50
        db.connectionsInUse shouldBe 0
    }

    "should handle database lock timeouts under heavy contention" {
        val shared = project("contended")
        repository.save(shared)

        // Twenty writers of one row: each write succeeds or says that it did not
        val results = atOnce(20) { writer ->
            (1..5).map { round ->
                val text = "writer $writer round $round"
                text to runCatching {
                    val loaded = repository.findById(shared.id)!!
                    loaded.updateDescription(text)
                    repository.save(loaded)
                }
            }
        }.flatten()

        results.mapNotNull { it.second.exceptionOrNull() } shouldBe emptyList()
        results.map { it.first } shouldContain repository.findById(shared.id)!!.description
        db.connectionsInUse shouldBe 0
    }

    "writers who add to the same row all keep what they added" {
        val unitOfWork = ExposedUnitOfWork(db.database)
        val shared = project("appended")
        repository.save(shared)

        atOnce(20) { writer ->
            unitOfWork.execute {
                val loaded = repository.findById(shared.id)!!
                loaded.updateDescription("${loaded.description} <$writer>")
                delay(5)
                repository.save(loaded)
            }
        }

        val kept = repository.findById(shared.id)!!.description!!
        (1..20).filterNot { "<$it>" in kept } shouldBe emptyList()
    }

    "should handle rapid connection acquisition and release" {
        atOnce(20) { worker ->
            repeat(20) {
                val made = project("rapid $worker-$it")
                repository.save(made)
                repository.exists(made.id) shouldBe true
                repository.delete(made.id)
            }
        }

        repository.findAll() shouldBe emptyList()
        db.connectionsInUse shouldBe 0
    }
})
