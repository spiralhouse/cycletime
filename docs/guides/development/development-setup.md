---
title: "Development setup"
type: guide
domain: [development, getting-started]
description: "Build CycleTime from source, run your build next to an installed one, try it as a plugin, and run the tests"
dependencies: []
related: [feature-workflow.md, ../testing/parallel-testing-guide.md, ../../concepts/testing/testing-strategy.md, ../../architecture/decisions/ADR-010-launch-architecture.md]
keywords: [development, setup, build, run, gradlew, plugin, ide]
estimated_time: 15 minutes
difficulty: beginner
last_updated: 2026-12-27
---

# Development setup

You need Java 21. Gradle comes with the repository. Docker is only needed to work on the container.

```bash
git clone https://github.com/spiralhouse/cycletime.git
cd cycletime
./gradlew installDist
```

The program is now `build/install/cycletime/bin/cycletime`.

## Run your build

Give it its own data folder and port. Without them it uses `~/.cycletime`, where your real tasks may be, and it refuses to start while an installed CycleTime is running.

```bash
export CYCLETIME_HOME=~/.cycletime-dev CYCLETIME_PORT=47900
build/install/cycletime/bin/cycletime serve
```

In another terminal with the same two variables:

```bash
build/install/cycletime/bin/cycletime status
build/install/cycletime/bin/cycletime dashboard
curl -H "Authorization: Bearer $(cat ~/.cycletime-dev/token)" http://127.0.0.1:47900/api/v1/projects
```

`./gradlew run` does the same as `serve`. After a change, stop the server with Ctrl+C, build and start again.

## Try it in Claude Code

To use only the server:

```bash
claude mcp add cycletime-dev -- env CYCLETIME_HOME=$HOME/.cycletime-dev CYCLETIME_PORT=47900 \
  "$PWD/build/install/cycletime/bin/cycletime" mcp
```

To test the whole plugin, with its commands and launcher:

```bash
scripts/build-test-plugin.sh --jar
claude plugin install cycletime --marketplace "$PWD/build/test-plugin"
```

Claude Code reads a plugin from a local folder in place, so after the next build you only need a new session.

Without `--jar` the script builds the native program. That needs `GRAALVM_HOME` and takes several minutes.

## Test

```bash
./gradlew unitTest          # fast, no database
./gradlew integrationTest   # database and HTTP
./gradlew systemTest        # whole program
./gradlew detekt            # style
./gradlew check             # what a pull request should pass
```

`./gradlew testWatch --continuous` runs the unit tests again on every change. To run one test class: `./gradlew unitTest --tests '*GetNextTaskAdapterTest'`.

The tests use their own data folder and databases in memory. They do not touch `~/.cycletime`.

## IDE

IntelliJ IDEA: open the folder as a Gradle project. The main class is `io.spiralhouse.cycletime.cli.MainKt`; without arguments it runs `serve`. Set the two variables from above in the run configuration.

## Problems

| What you see | Reason |
|---|---|
| `CycleTime is already running for ...` | Another server uses this data folder. Set `CYCLETIME_HOME`, or stop it with `cycletime stop`. |
| Everything answers `401` | The token is missing from the request, or is from another data folder |
| A version like `0.1.0-SNAPSHOT` | The clone has no tags. `git fetch --tags` |
