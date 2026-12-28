---
title: "Settings"
type: guide
domain: [getting-started, configuration]
description: "Environment variables that change where CycleTime keeps its data, how its server runs and what it logs"
dependencies: [installation-guide.md]
related: [troubleshooting.md, ../../operations/deployment-guide.md, ../team-server.md]
keywords: [configuration, settings, environment, port, logging, data-home]
estimated_time: 5 minutes
difficulty: beginner
last_updated: 2026-12-27
---

# Settings

You do not need any of these for normal use. CycleTime has no settings file; it reads environment variables. The theme, how long deleted items are kept, and the Linear and GitHub keys are on the Settings page of the [dashboard](../dashboard/using-the-dashboard.md#settings).

To set one for the plugin, put it in `~/.claude/settings.json` and start a new session:

```json
{
  "env": {
    "CYCLETIME_IDLE_MINUTES": "240"
  }
}
```

The background server reads its settings when it starts. If it is running, stop it first with `~/.cycletime/bin/cycletime stop`.

## Data and server

| Variable | Default | What it does |
|---|---|---|
| `CYCLETIME_HOME` | `~/.cycletime` | Folder for all data. A relative path is taken from your home folder, never from the current one. |
| `CYCLETIME_PORT` | `47821`, or a free port if that is in use | Port of the server. If you set it, no other port is tried. |
| `CYCLETIME_IDLE_MINUTES` | `60` for the background server, `0` for `cycletime serve` | The server stops after this many minutes without requests. `0` means never. |
| `CYCLETIME_NO_BROWSER` | not set | If set, `cycletime dashboard` only prints the link |
| `CYCLETIME_LOG_LEVEL` | `INFO` | How much goes into the log: `DEBUG`, `INFO`, `WARN` or `ERROR` |

If you use another `CYCLETIME_HOME`, set it in your terminal as well. Otherwise `cycletime status` and `cycletime backup` look at the default folder.

## Only when you start the server yourself

These apply to `cycletime serve`, for example in a container. The server that Claude Code starts ignores `HOST` and `DATABASE_URL`, because those often belong to the project you are working on.

| Variable | Default | What it does |
|---|---|---|
| `CYCLETIME_MODE` | `local` | `local` for one person, `team` for a shared server. See the [team server guide](../team-server.md) for what team mode needs. |
| `HOST` | `127.0.0.1` in local mode | Address to listen on. Keep it as it is outside a container. |
| `CYCLETIME_ALLOWED_HOSTS` | only names of the local machine | More host names a request may be addressed to, separated by commas |
| `DATABASE_URL` | the file in `CYCLETIME_HOME/data` | Another H2 database, as a JDBC address. Without `WRITE_DELAY=0` in the address, a crash can lose the last changes. |
| `METRICS_ENABLED` | `true` | `false` turns off `/metrics` |
| `OPENAPI_ENABLED` | `true` | `false` turns off `/openapi.yaml` |

## Plugin launcher, for testing

| Variable | What it does |
|---|---|
| `CYCLETIME_BINARY` | Path of a program to run instead of the released one |
| `CYCLETIME_DOWNLOAD_BASE` | Where to download from instead of the GitHub release. The checksum still has to match. |
