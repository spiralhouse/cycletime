---
title: "Recovery checklist"
type: guide
domain: [troubleshooting, operations]
description: "Steps to get CycleTime running again, from a restart to restoring a damaged database"
dependencies: []
related: [error-codes.md, ../../getting-started/troubleshooting.md, ../../getting-started/installation-guide.md]
keywords: [recovery, restart, backup, restore, damaged-database, checklist]
estimated_time: 5 minutes
difficulty: beginner
last_updated: 2026-12-27
---

# Recovery checklist

Go from top to bottom and stop when it works. Nothing here deletes your data. The commands use this short form:

```bash
alias cycletime=~/.cycletime/bin/cycletime
```

## 1. See what is going on

```bash
cycletime status
cat ~/.cycletime/logs/last-start-error.txt
tail -n 50 ~/.cycletime/logs/cycletime.log
```

The second file exists only if a start has failed.

## 2. Restart

```bash
cycletime stop
```

Then reconnect `cycletime` under `/mcp` in Claude Code, or start a new session. The server starts again with it. Your data is on disk; stopping loses nothing, even if the program was killed.

## 3. Save what is there

```bash
cycletime backup ~/before-repair.zip
```

If this fails, copy the whole folder `~/.cycletime/data` while the server is stopped.

## 4. Put a backup back

Do this if the start error mentions the database, or if data is missing.

```bash
ls -lt ~/.cycletime/backups
cycletime restore ~/.cycletime/backups/<file> --stop
```

| Name of the file | Made |
|---|---|
| `cycletime-daily-...` | Once a day |
| `cycletime-pre-migration-...` | Before an update changed the database |
| `cycletime-pre-restore-...` | Before a restore |
| `cycletime-manual-...` | By `cycletime backup` |
| `cycletime-damaged-....mv.db` | By a restore that could not read the present database |

A restore saves the present data first, even a database that can no longer be read. It then says how many projects and tasks came back.

## 5. Check

```bash
cycletime status
```

In a session: `/cycletime:status`. Compare the projects with what you expect. What you did after the backup was made is missing; tell Claude, so that it can mark that work as done again.

## If it still does not work

Open an [issue](https://github.com/spiralhouse/cycletime/issues). [What to include](../../getting-started/troubleshooting.md#still-stuck). Keep the folder `~/.cycletime` until it is solved.
