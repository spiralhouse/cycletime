---
title: "CycleTime documentation"
type: reference
domain: [documentation]
description: "Start page of the documentation, sorted by what you want to do"
dependencies: []
related: [../README.md, contributing/document-standards.md]
keywords: [documentation, index, overview]
last_updated: 2026-12-28
---

# CycleTime documentation

New here? Read the [README](../README.md) first.

## Use it

- [Install](guides/getting-started/installation-guide.md)
- [Your first project](guides/getting-started/quick-start-guide.md)
- [Troubleshooting](guides/getting-started/troubleshooting.md)
- [Dashboard and settings](guides/dashboard/using-the-dashboard.md)
- [How the next task is chosen](reference/next-task.md)
- [Sync with Linear and GitHub Issues](guides/sync.md)
- [Restore deleted projects and tasks](guides/operations/soft-deletion-recovery.md)
- [Limits](reference/limitations.md)

## Run it your way

- [Settings](guides/getting-started/configuration-guide.md)
- [Connect without the plugin](guides/getting-started/mcp-client-setup-guide.md)
- [Run in Docker](operations/deployment-guide.md)
- [Team server](guides/team-server.md)
- [Logs, health and metrics](guides/operations/observability-guide.md)
- [Recovery checklist](guides/troubleshooting/mcp/recovery-checklist.md), [error messages](guides/troubleshooting/mcp/error-codes.md)

## Look something up

- [MCP tools](reference/mcp-tools.md), [MCP resources](reference/api/mcp-resources-reference.md)
- [REST API quick start](guides/getting-started/api-quick-start.md), [REST API reference](reference/api/rest-api-reference.md)
- [Plugin: commands, permissions, removal](../plugin/README.md)

## Work on it

- [Contributing](../CONTRIBUTING.md), [development setup](guides/development/development-setup.md)
- [Launch architecture](architecture/decisions/ADR-010-launch-architecture.md): the current design. Where another document says something else, this one is right.
- [Architecture overview](architecture/overview.md), [decisions](architecture/decisions/) and [older decisions](reference/adr/)
- [How the web pages are built](concepts/dashboard/dashboard-architecture-concept.md)
- [Testing strategy](concepts/testing/testing-strategy.md), [tests in parallel](guides/testing/parallel-testing-guide.md)
- [CI/CD pipeline](concepts/cicd/cicd-pipeline-concept.md), [release guide](guides/operations/release-process-guide.md)
- [Definition of done](reference/definition-of-done.md)

## Folders

| Folder | Holds |
|---|---|
| `concepts/` | What something is and why |
| `patterns/` | How we solve a kind of problem in the code |
| `examples/` | Code to look at |
| `guides/` | Steps to do something |
| `reference/` | Things to look up |
| `architecture/` | Design and decisions |
| `launch/` | Drafts of texts for the release |
| `archive/` | Old documents. Do not follow them. |

Before you add a page, read [document standards](contributing/document-standards.md) and [metadata](contributing/metadata-schema.md). There are [templates](.templates/).
