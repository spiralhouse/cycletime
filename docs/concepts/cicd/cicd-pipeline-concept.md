---
title: "CI/CD pipeline"
type: concept
domain: [cicd, devops]
description: "Which GitHub Actions workflows exist, what starts them, what they check, and why none of them publishes on its own"
dependencies: []
related: [../../guides/operations/release-process-guide.md, ../testing/testing-strategy.md, ../../guides/testing/parallel-testing-guide.md]
keywords: [cicd, github-actions, workflows, build, test, release, approval]
last_updated: 2026-12-27
---

# CI/CD pipeline

Testing is automatic. Publishing is not: a person starts a release and a reviewer approves it. A merge to `main` publishes nothing.

| Workflow | Starts | Does | Publishes |
|---|---|---|---|
| `cicd.yml` | Pull request to `main` or `develop`, push to them, or by hand | Compiles, tests and builds | Nothing. Its token can only read. |
| `native-test.yml` | By hand | Builds the native programs and installs the plugin on clean machines | Nothing |
| `native-build.yml` | Called by `native-test.yml` and `release.yml` | The build itself | Nothing |
| `release.yml` | By hand, from `main` | Builds, waits for approval, then publishes | GitHub release; container image if asked |
| `promote.yml` | By hand | Moves a container tag to an image that exists | A container tag |
| `claude.yml`, `claude-code-review.yml` | Comments and pull requests | Runs Claude Code when `@claude` is mentioned, and reviews pull requests. Can push to a branch. | Nothing |

## What a pull request goes through

```mermaid
graph LR
    V[version] --> C[compile]
    C --> U[unit tests]
    C --> I[integration tests]
    C --> S[system tests]
    Q[detekt]
    U --> B[build jar]
    I --> B
    S --> B
    Q --> B
    B --> R[validate]
    D[dependency scan] --> R
```

- The three test jobs run at the same time after compiling.
- The detekt step and the dependency scan report findings but do not fail the run at the moment.
- `build` runs on `main` only. It makes the fat jar and the distribution, which are kept as artifacts of the run and are not released.
- A change that touches only documentation (`**.md`, `docs/**`, `.claude/**`) does not start this workflow.

A new push to the same branch or pull request cancels the run before it. Releases and promotions are never cancelled this way; a second one waits.

## Versions

The build works out a version from the git tags and the commit messages (`./gradlew printCleanVersion`). This is the version of CI builds. The version of a release is the one typed into `release.yml`.

## Why publishing is manual

The plugin runs a program on people's machines. So each release is built on every platform, installed from scratch there, checked against its checksums, and looked at by a person before it goes out. See the [release guide](../../guides/operations/release-process-guide.md).

## When a run fails

- **A test fails only sometimes.** Find the cause; do not just run it again. Queries without an `ORDER BY` and tests that share a database have been the usual ones.
- **The version looks wrong.** The `version` job falls back to `git describe` if Gradle does not answer. It needs the full history and the tags. Look at the log of that job.
- **The coverage upload fails.** This does not fail the run.

You can run the same checks on your machine: `./gradlew check`.
