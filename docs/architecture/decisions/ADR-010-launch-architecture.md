---
title: "ADR-010: Launch architecture"
type: reference
domain: [architecture, plugin, sync, auth, billing]
description: "Contracts shared by the launch work: one local server per user, stdio bridge, next-task rule, sync, accounts and billing"
dependencies: [ADR-008-soft-deletion-pattern.md]
related: [../../reference/SPI-912-plugin-repositioning-decision.md]
keywords: [plugin, daemon, bridge, next-task, sync, tenancy, billing]
last_updated: 2026-12-27
---

# ADR-010: Launch architecture

**Status**: Accepted. Overrides `docs/reference/limitations.md` on team coordination and two-way sync.

## One program, two modes

One executable, `cycletime` (native binary; the same commands work as `java -jar cycletime-server.jar`).

| Command | Does |
|---|---|
| `serve` (also: no arguments) | Runs the HTTP server in the foreground |
| `mcp` | Stdio MCP bridge. Starts the background server if needed, then relays JSON-RPC |
| `status`, `stop` | Reports on / stops the background server |
| `dashboard` | Prints (and opens) a one-time sign-in link to the local dashboard |
| `backup [file]`, `restore <file>` | Copies the data out / back in |
| `version` | Prints the version |

`CYCLETIME_MODE=local` (default): one person, one machine. Binds `127.0.0.1` only.
`CYCLETIME_MODE=team`: a shared server with user accounts, teams and billing. Needs GitHub OAuth
settings and `SESSION_SECRET`; refuses to start without them. No fallback secrets exist in either mode.

## Data home

`CYCLETIME_HOME`, default `~/.cycletime`, directory mode 0700:

    data/cycletime.mv.db   the database, never relative to the start folder
    token                  random bearer token, mode 0600
    server.json            {"pid","port","version","startedAt"} of the running server
    server.lock            held for the life of the server, so there is only ever one
    logs/  backups/  bin/

Docker declares `/app/data` as a volume. `DATABASE_URL` still overrides the location.
A commit is on disk before the caller is told it succeeded (`WRITE_DELAY=0`), so `kill -9` loses nothing.
Schema changes go through numbered migrations recorded in `schema_migrations`; a backup is taken before
any migration runs on an existing database. Ranges: 1-9 runtime, 10-19 core, 20-29 accounts,
30-39 sync, 40-49 billing, 50-59 settings/dashboard. Each feature defines its tables in its own package and adds
one line per table to `TableRegistry`.

## Agent connection

Claude Code starts `cycletime mcp` over stdio. The bridge finds or starts the one server, then sends
each message to `POST http://127.0.0.1:<port>/mcp` with:

    Authorization: Bearer <token>
    X-CycleTime-Workspace: <git root, else working folder>   (percent-encoded UTF-8)
    X-CycleTime-Client-Session: <id unique to this bridge process>

`/mcp`, `/api/**`, `/dashboard/**`, `/metrics` and `/openapi.yaml` all refuse unauthenticated calls.
`/health` stays open and reveals only up/down and version. If the server dies, the bridge restarts it
and resends requests that never reached it. A newer bridge asks an older server to stop and starts its own.

In team mode the same `/mcp` accepts personal access tokens and OAuth 2.1 access tokens (MCP
authorization spec: protected-resource metadata, dynamic client registration, PKCE), so
`claude mcp add --transport http` opens a browser sign-in.

`application/context/RequestContext.kt` carries principal, workspace and client session through coroutines.
In team mode, a missing principal sees nothing: access control lives in the repositories and denies by default.

## Next-task rule

The user-facing statement of this rule lives in `docs/reference/next-task.md`; code and docs must agree.

A task is **ready** when all hold: it is a leaf (no live children), its status is backlog, to do or in
progress, it is not marked blocked, every blocker is done or canceled, and the same is true of every ancestor's blockers.
A parent counts as done when its status is done; it moves to done by itself when its last child finishes.

Order among ready tasks:

1. A task this caller already has in progress (resume before starting anything new).
2. Highest urgency, where a task inherits the priority of the most urgent unfinished task waiting on it.
3. Position in the project (explicit order, else creation order).

`get_next_task` never returns a task that another live session has claimed. Starting a task claims it.
In local mode a claim counts only while the bridge process that made it is alive (process id and start time),
so claims from before a restart never count, and a live but silent session keeps its task. In team mode the
bridge sends a heartbeat and a claim lapses after 30 minutes without one. An interrupted task is the first
answer for the next session in that folder, with a reason that says it was interrupted.

A folder belongs to the project it was linked to; its subfolders and git worktrees count as the same folder.
An unlinked folder never uses another folder's project: tools refuse, name the projects, and say how to link.
The answer says why the task was chosen. If nothing is ready it says what everything is waiting for.

## Sync

State-based, not event-based. Each linked issue stores the last agreed version (the base). A sync
compares base, local and remote field by field: one side changed, take it; both changed to the same value, fine;
both changed differently, the newer edit wins and the losing value is kept in `sync_conflicts`, visible and restorable.
Creation is idempotent (Linear: client-chosen id; GitHub: hidden marker in the body), so a crash never duplicates.
A side that deletes never destroys an edit made on the other side.

## Accounts and billing

Tables: users, teams, memberships, invitations, api_tokens, oauth clients/codes/tokens, subscriptions,
billing_events. `projects.team_id` ties work to a team. Local mode is free and has no account.
Team plan: $16 per seat per month through Stripe Checkout. The server refuses live Stripe keys unless
`CYCLETIME_ALLOW_LIVE_BILLING=true` is also set. Webhooks are signature-checked and processed once.

## Distribution

This repository is its own marketplace. The one install command:

    claude plugin install cycletime --marketplace spiralhouse/cycletime

The plugin holds a small POSIX `sh` launcher. It fetches the native binary for the platform on first run, checks it against
a SHA-256 shipped in the plugin, and stores it under `~/.cycletime/bin/<version>/`. `CYCLETIME_BINARY` overrides it for testing.
Nothing is released, listed or announced without the owner's yes.
