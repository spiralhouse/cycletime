---
title: "Limits"
type: reference
domain: [architecture, product]
description: "What CycleTime does not do, on purpose or not yet, and the limits of what it does"
dependencies: []
related: [../architecture/decisions/ADR-010-launch-architecture.md, next-task.md, ../guides/sync.md, ../guides/team-server.md, PRD.md]
keywords: [limits, limitations, scope, boundaries, platforms]
last_updated: 2026-12-28
---

# Limits

CycleTime keeps a plan and tells Claude Code what comes next. This page says where that ends. [ADR-010](../architecture/decisions/ADR-010-launch-architecture.md) has the design behind it.

## On purpose

These are left out so that CycleTime stays small. We do not plan to add them.

- **It does not run agents.** It starts no sessions, gives no orders to agents and does nothing while no session asks it. It keeps two sessions off the same task, and that is all the coordination there is.
- **It does not think.** The next task comes from a fixed [rule](next-task.md), not from a model. Splitting a goal into tasks is done by Claude, and you accept the result.
- **It does not check the work.** A task is done when Claude or you say so. CycleTime only refuses if its blockers are still open, and that refusal can be overridden with a reason.
- **It does not manage time or people.** There are no sprints, deadlines, time tracking, workload, forecasts or reports. An estimate is a number that you can store.
- **It does not touch your code.** It creates no branches, pull requests or releases, and writes nothing into your project folder.

## Not released

- There is no published plugin release yet. The install command works once there is one. Until then, [build it](../guides/getting-started/installation-guide.md#install-before-the-release).
- Tools, commands and the REST API can still change before version 1.0. Your data is carried over: the database is updated in place, after a backup.

## Platforms

| | |
|---|---|
| macOS arm64, x64 | Supported |
| Linux x64, arm64 with glibc 2.31 or newer | Supported |
| Other Linux systems, for example Alpine | Needs Java 21 |
| Windows | Only inside WSL. There is no Windows program. |
| MCP clients other than Claude Code | May work. Not tested. |

## Data

- **One database per user on one machine.** Two machines do not see the same local plan. To share one, use a [team server](../guides/team-server.md), or keep both in step with the same Linear team or GitHub repository through [sync](../guides/sync.md).
- **Not encrypted.** The database is a normal file that only your user can read. Anyone who can read your files can read your tasks.
- **Do not put `~/.cycletime` on a network drive or in a synced folder.** The database needs a real local disk.
- **Automatic backups are on the same disk.** Copy one elsewhere if you need it to survive the disk.
- **Backups are for everything.** You cannot restore a single project from one.
- **Deleting hides first and erases later.** Deleted things are kept for 30 days unless you chose otherwise in Settings, then a daily clean-up removes them. Backups made before that still hold them. If something must be gone now, delete the database and its backups.

## Tasks

- There are three levels: epic, story and subtask. A subtask has no children.
- A task can wait only for tasks in CycleTime, not for a date or for something outside.
- A session that is silent for 30 minutes loses its claim. Work that takes longer without a call to CycleTime may be offered to another session. It is then shown as something to resume.
- Two sessions can still change the same file. CycleTime knows tasks, not files.
- **The last change to a description or to the labels wins.** A new description, or a new list of labels, replaces the old one, and nothing checks whether someone else changed it since you read it. This holds for Claude's tools, and for descriptions sent to the REST API. Blockers are added and removed one by one, so those are not lost this way.

## Claude

- Claude decides when to call CycleTime. The plugin tells it to ask at the start of work and to report at the end. It can forget. If the plan and the code differ, tell it to bring the plan up to date.
- What Claude reads from the plan uses part of its context, and is sent to the model like everything else in your session.
- Claude Code asks for permission for the tools. [How to allow them](../../plugin/README.md#permission-questions).

## Sync

Sync covers Linear and GitHub Issues, and no other tracker. It runs while the CycleTime server runs. What is carried over and what is not is in the [sync guide](../guides/sync.md).
