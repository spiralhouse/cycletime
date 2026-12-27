---
title: "Dependency injection"
type: pattern
domain: [architecture, dependency-injection]
description: "How services are wired with Ktor's own dependency injection: constructor parameters, one place for registration, replacements in tests"
dependencies: [../../concepts/architecture/domain-driven-design.md]
related: [../testing/unit-test-pattern.md, ../testing/integration-test-pattern.md]
keywords: [dependency-injection, ktor, constructor-injection, testability]
last_updated: 2026-12-27
---

# Dependency injection

A class says in its constructor what it needs. It does not create it and does not look it up. All wiring is in one file, `infrastructure/di/Dependencies.kt`, with the dependency injection that is part of Ktor.

## The class

It asks for interfaces, so that a test can pass something else:

```kotlin
class WorkspaceService(
    private val projectRepository: ProjectRepository,
    private val agentState: AgentStateRepository,
    private val unitOfWork: UnitOfWork,
    private val timeProvider: TimeProvider
)
```

Services and domain classes know nothing about Ktor.

## Registration

```kotlin
fun Application.configureDependencies(database: Database, timeProvider: TimeProvider? = null) {
    dependencies {
        provide<TimeProvider> { timeProvider ?: SystemTimeProvider() }
        provide<Database> { database }

        provide<ExposedProjectRepository> {
            ExposedProjectRepository(timeProvider = resolve(), database = resolve())
        }

        provide<WorkspaceService> {
            WorkspaceService(
                projectRepository = resolve<ExposedProjectRepository>(),
                agentState = resolve<ExposedAgentStateRepository>(),
                unitOfWork = resolve<ExposedUnitOfWork>(),
                timeProvider = resolve()
            )
        }
    }
}
```

This is shortened; the real file has more services. There is one instance of each for the life of the server. Repositories are registered under their concrete class, so name that class in `resolve`.

## Use

In an `Application` extension, ask for the type:

```kotlin
val nextTasks: NextTaskService by dependencies
```

Do this at the edge: in routes and start-up code. Not in services.

## Add a service

1. Write the class with its needs as constructor parameters.
2. Add a `provide` block after the things it needs.
3. Use it in a route, or start it in `installFeatures()` in `FeatureModules.kt` if it works in the background.

## In tests

A unit test needs no container. Call the constructor:

```kotlin
val service = WorkspaceService(projects, agentState, unitOfWork, FixedTimeProvider(start))
```

An integration test starts the services with a database in memory. See the helpers `testSDKApplication` and `DatabaseTestHelper` in `src/test/kotlin/io/spiralhouse/cycletime/test/utils`.

## Avoid

- `Instant.now()` in a service or a rule. Take a `TimeProvider`.
- A global `object` that holds state. Tests then disturb each other.
- Passing the container itself into a class. It hides what the class needs.
