---
title: "Tests in parallel, features in parallel"
type: guide
domain: [testing, development, workflow]
description: "What runs in parallel in the test suites, how to write tests that allow it, and how to work on several features at once with worktrees"
dependencies: [../../concepts/testing/testing-strategy.md]
related: [../development/branching-strategy.md, ../development/feature-workflow.md, ../../reference/worktree-operations.md, ../../patterns/testing/integration-test-pattern.md]
keywords: [testing, parallel, isolation, worktree, gradle]
estimated_time: 10 minutes
difficulty: intermediate
last_updated: 2026-12-27
---

# Tests in parallel, features in parallel

## What runs in parallel

| Task | Processes | Inside a process |
|---|---|---|
| `unitTest` | Half the CPU cores | Several tests at once |
| `integrationTest` | Half the CPU cores | A few tests at once, because they share the database engine |
| `systemTest` | One | One test at a time, because these measure time |

`./gradlew testAll` runs the three after each other. `./gradlew ciTest` runs the unit tests first and then the other two. In CI they are three separate jobs.

Kotest looks for tests in one thread (`kotest.framework.discovery.parallel=false`). Doing that in parallel led to errors when several processes started together. Leave it off.

## Write tests that can run together

**Own database.** Take a new one in memory for each test. The helpers do this for you:

```kotlin
class ProjectListTest : StringSpec({
    "a new server has no projects" {
        testSDKApplication {
            val response = client.post("/mcp") {
                header("Content-Type", "application/json")
                setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")
            }
            response.status shouldBe HttpStatusCode.OK
        }
    }
})
```

**Own time.** Pass a `TimeProvider` and move it forward. Do not use `delay` to wait for something to expire.

**Own port.** Let the system choose: port `0`.

**No shared state.** Nothing mutable in an `object` or in a `val` that several tests use. System properties are shared by the whole process.

**Say the order you want.** Without an `ORDER BY`, the database may return rows in another order when the machine is busy.

If a test fails only in the full run, run its class alone and then the whole task again. If only the second fails, it shares something with another test.

## Several features at once

Give each feature its own branch in its own folder:

```bash
git worktree add ../cycletime-spi-123 -b feat/spi-123-short-name origin/main
```

Each worktree has its own `build` folder, so tests in two of them do not disturb each other. They do share the CPU: two full test runs at once can take longer than one after the other, and slow machines reach the time limits.

If you run servers in several worktrees, give each its own `CYCLETIME_HOME` and `CYCLETIME_PORT`. See [development setup](../development/development-setup.md#run-your-build).

Features are good to do in parallel when they touch different files. Database migrations are not: they are numbered, and two branches with the same number collide.

More commands: [worktree operations](../../reference/worktree-operations.md).
