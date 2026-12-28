---
title: "Dashboard and Settings"
type: guide
domain: [ui, dashboard, settings]
description: "How to open the dashboard, follow and move work on the board, and change settings"
dependencies: []
related: []
keywords: [dashboard, board, settings, theme, retention, backup, api keys]
audience: [users]
last_updated: 2026-12-28
---

# Dashboard and Settings

The dashboard shows the same projects and issues your agent works with. Nothing is cached, and open pages follow changes by themselves within a few seconds.

## Open it

```bash
cycletime dashboard
```

The command prints a link that signs this browser in. It works once; after that you stay signed in for 7 days. All styles and scripts come from CycleTime itself, so the dashboard also works offline.

## What you see

- **Projects**: every project with its progress. A task is an issue without subtasks; issues that only group others are not counted.
- **Overview** of a project: the task CycleTime gives the next agent that asks, and why; what is in progress; and the plan. Looking at this page does not reserve the task.
- **Board**: tasks by status. A card that cannot start says what it waits for. Each column shows up to 50 cards and links to the rest.
- **Issues**: all issues, filtered by text or key, status, type, priority or label. Choose 25, 50, 100 or 200 per page; this browser remembers it.
- **Issue**: description, subtasks, what blocks it, and what it blocks.

## Move a task

Drag its card to another column, or open **Move** on the card and choose a status. The second way works with a keyboard and without scripts. The issue page has the same buttons.

The rules are the same as for an agent. A task with open blockers does not start, and the page says why. If an agent changed the task while your page was open, your move is refused rather than overwriting it.

If someone else is working on the task, the page says so and asks why you take it over. Your reason is added to the task. On a team server you are told who it is, such as "Ann is working on it (Claude Code, since 5 min)".

Starting a task here reserves it for you for 30 minutes, also when the server restarts. After that, an agent that asks for work may be offered it.

## Settings

Open **Settings** in the header.

| Setting | Values | Default | Applies to |
|---------|--------|---------|------------|
| Theme | system, light, dark | system | You, in every browser |
| Days to keep deleted items | 1 to 365 | 30 | All data here, or one team on a team server |
| Linear key, GitHub key | the key | none | All data here, or one team on a team server |

**Deleted items.** A clean-up runs when the server starts and then daily. It removes for good what was deleted longer ago than this setting allows. If a shorter period would remove something, you are told how many items and asked to confirm. `RETENTION_ENABLE_AUTO_PURGE=false` switches the clean-up off, and `RETENTION_PERIOD` (such as `P60D`) changes the default.

**Tracker keys.** Keys are stored encrypted in the CycleTime folder. Only their last four characters are ever shown. On your own computer, a key in `LINEAR_API_KEY` or `GITHUB_TOKEN` is used when none is saved.

**Your data** (not on a team server). Shows the folder, the database size and the backups, and takes a backup when you ask. To go back to one, run `cycletime restore <file> --stop` in a terminal. It stops the server and backs up the current data first.

On a team server, only a team's owners see and change its settings.

If a setting was changed elsewhere while your page was open, saving that setting changes nothing. The page tells you and shows the current value.

## Settings over HTTP

| Request | Does |
|---------|------|
| `GET /api/v1/settings` | Returns the settings, with keys hidden |
| `POST /api/v1/settings` | Changes the settings in the body and leaves the others alone |
| `POST /api/v1/settings/validate` | Checks a change without saving it |
| `POST /api/v1/settings/reset` | Restores the defaults; saved keys stay |

```json
{ "theme": "dark", "retentionDays": 60, "linearKey": "lin_api_..." }
```

- Posting back what `GET` returned changes nothing. An empty string removes a key.
- `shown` in the answer to `GET` repeats what you read. Leave it in when you post a change back. If one of the settings you send has changed since, nothing is saved and you get 409 with the current values in `changed`. Without `shown`, what you send replaces what is there.
- Wrong values answer 400 with an `errors` object that names each field.
- A shorter retention that would remove items answers 409 with `wouldPurge`. Send `"confirm": true` to accept.
- On a team server, add `"team": "<id>"` (or `?team=<id>` to read) if you manage several teams.
