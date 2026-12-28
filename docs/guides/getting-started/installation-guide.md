---
title: "Install CycleTime"
type: guide
domain: [getting-started, plugin]
description: "Install, update, move and remove the CycleTime plugin for Claude Code, and where its data lives"
dependencies: []
related: [quick-start-guide.md, troubleshooting.md, configuration-guide.md, ../../../plugin/README.md]
keywords: [install, plugin, claude-code, update, uninstall, backup, restore, move]
estimated_time: 5 minutes
difficulty: beginner
last_updated: 2026-12-28
---

# Install CycleTime

> **Not released yet.** The command below works once the first plugin release is published. Until then, [build the plugin yourself](#install-before-the-release).

## What you need

- Claude Code
- macOS 11 or newer (Apple or Intel), or Linux with glibc 2.31 or newer (x86_64 or arm64). Debian 11 and Ubuntu 20.04 are new enough.
- `curl` or `wget`, and access to github.com for the first start

On Alpine Linux and on other processors, CycleTime needs Java 21 or newer. On Windows, install it inside WSL.

## Install

In a terminal:

```bash
claude plugin install cycletime --marketplace spiralhouse/cycletime
```

or in Claude Code, with a slash in front:

```
/plugin install cycletime --marketplace spiralhouse/cycletime
```

Start a new Claude Code session. The first one downloads the CycleTime program from the GitHub release and compares it with the checksum in the plugin. If they differ, the download is deleted and not run. You can use Claude while this happens.

An older Claude Code may not know `--marketplace`. The [plugin README](../../../plugin/README.md#install) has the two commands to use instead.

## Check that it works

Start a session, give the download a minute, and run this in a terminal:

```bash
~/.cycletime/bin/cycletime status
```

It shows the version and the address of the server. If the file does not exist, the download is not finished or has failed; `/mcp` in Claude Code shows why. `claude mcp list` is not enough as a check: it can say "connected" while the download is still running.

You can also ask Claude "what should I work on next?". In a folder without a project it says so and offers to plan one.

Next: [your first project](quick-start-guide.md).

## Where things are

| Path | What |
|---|---|
| `~/.cycletime/data/cycletime.mv.db` | The database with your projects and tasks |
| `~/.cycletime/backups/` | Backups |
| `~/.cycletime/logs/` | Logs |
| `~/.cycletime/token` | The key programs on your machine use to reach the server. Do not share it. |
| `~/.cycletime/bin/` | The program itself. `~/.cycletime/bin/cycletime` is always the current one. |

All your projects share one database. CycleTime writes nothing into your project folders.

One background server serves all your Claude Code sessions. It starts when a session needs it and stops after an hour without requests. It listens on `127.0.0.1` only.

## Commands in a terminal

The program is not on your `PATH`. Use its full path, or make an alias:

```bash
alias cycletime=~/.cycletime/bin/cycletime
```

| Command | What it does |
|---|---|
| `cycletime status` | Shows whether the server runs, its address and its data folder |
| `cycletime stop` | Stops the server. The next session starts it again. |
| `cycletime dashboard` | Prints a sign-in link for the dashboard and opens it. The link works once, for five minutes. |
| `cycletime backup [file]` | Saves a copy of all data. Without a file name it goes to `~/.cycletime/backups`. |
| `cycletime restore <file> --stop` | Stops the server and puts a backup back. The present data is saved first. |
| `cycletime version` | Prints the version |

## Coming from an earlier version

Earlier versions kept the database as `cycletime.mv.db` in the folder the server was started from. Stop the old server, then bring that file over:

```bash
~/.cycletime/bin/cycletime restore /path/to/cycletime.mv.db --stop
```

Projects and tasks are upgraded to the new format and get keys such as `APP-1`. The old file is left as it was, and the data CycleTime held before the restore is saved first.

### Changed since 0.7

Scripts and instructions written for 0.7 may need these changes.

| Before | Now |
|---|---|
| `session_create_session`, `session_get_session`, `session_get_active_session` | Gone. The server knows which session is calling. Just call `session_get_next_task` |
| `session_list_sessions`, `session_list_active_sessions` | Gone. Read the resources `cycletime://sessions` and `cycletime://sessions/active` |
| The `workflow_*` tools and workflow resources | Gone, without a replacement. They returned placeholders. Use tasks, their order and what blocks them |
| Making a task wait twice for the same task was an error | It changes nothing |
| Restoring a project left its tasks deleted | The tasks deleted together with it come back. Tasks deleted earlier stay deleted |
| Titles, project names and labels could hold line breaks | They are one line. Line breaks, control characters and text-direction overrides are refused |

## Update

```bash
claude plugin marketplace update spiralhouse
claude plugin update cycletime@spiralhouse
```

Then start a new session. The new version replaces a running older server by itself. If the database needs a change, CycleTime makes a backup first.

## Back up

CycleTime makes a backup when the server starts and the last daily one is a day old. It keeps seven. Copies on the same disk do not help when the disk fails, so save one elsewhere from time to time:

```bash
~/.cycletime/bin/cycletime backup /path/to/other/disk/cycletime.zip
```

`backup` works while CycleTime is in use. It does not overwrite a file that exists.

## Move to another machine

1. On the old machine: `~/.cycletime/bin/cycletime backup ~/cycletime.zip`
2. Copy the file to the new machine and install the plugin there. Start one session, so that the program is downloaded.
3. On the new machine: `~/.cycletime/bin/cycletime restore ~/cycletime.zip --stop`

A project is linked to the path of its folder. If the folder has another path on the new machine, tell Claude once which project it is, for example "use the project Demo shop here".

## Remove

```bash
~/.cycletime/bin/cycletime stop
claude plugin uninstall cycletime@spiralhouse
claude plugin marketplace remove spiralhouse
rm -rf ~/.cycletime/bin
```

This leaves your data in place. To delete it as well, delete the folder `~/.cycletime`. That also deletes the backups in it and cannot be undone.

## Install before the release

You need Java 21 and Python 3. From a copy of the repository:

```bash
git clone https://github.com/spiralhouse/cycletime.git
cd cycletime
scripts/build-test-plugin.sh --jar
claude plugin install cycletime --marketplace "$PWD/build/test-plugin"
```

The program is inside this plugin, so nothing is downloaded from a release. With `GRAALVM_HOME` set to a GraalVM 25, leave out `--jar` to build a program that runs without Java.

A plugin built with `--jar` does not create `~/.cycletime/bin/cycletime`. Use `build/test-plugin/plugin/bin/cycletime` for the terminal commands instead.
