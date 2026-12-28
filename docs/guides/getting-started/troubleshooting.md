---
title: "Troubleshooting"
type: guide
domain: [getting-started, troubleshooting]
description: "What to do when CycleTime does not install, does not connect, or does something you did not expect"
dependencies: [installation-guide.md]
related: [quick-start-guide.md, configuration-guide.md, ../troubleshooting/mcp/recovery-checklist.md, ../troubleshooting/mcp/error-codes.md]
keywords: [troubleshooting, download, connection, server, port, dashboard, permissions, logs]
estimated_time: 5 minutes
difficulty: beginner
last_updated: 2026-12-27
---

# Troubleshooting

Start with these two. They answer most questions:

```bash
~/.cycletime/bin/cycletime status
tail -n 50 ~/.cycletime/logs/cycletime.log
```

"CycleTime is not running" is normal when no session is open. The next session starts it.

## Installing

**`error: unknown option '--marketplace'`**
Your Claude Code is older than the one-command install. Update it, or use the [two commands](../../../plugin/README.md#install).

**"no CycleTime ... program has been released for ... yet"**
There is no release for this version or for your machine. CycleTime is not released yet; see [install before the release](installation-guide.md#install-before-the-release).

**"could not download ..."**
The program comes from a GitHub release. Check that the machine can reach `github.com` and `release-assets.githubusercontent.com`. Then run `/mcp` in Claude Code and reconnect `cycletime`, or start a new session.

**"does not match its checksum"**
The file was changed or cut short on the way, for example by a proxy. It has been deleted. Try again on another network. If it happens again, please [report it](https://github.com/spiralhouse/cycletime/issues).

**"there is no native CycleTime for ...; install Java 21 or newer"**
On this system CycleTime runs as a Java program. Install Java 21 and start a new session.

## Connecting

**Claude has no CycleTime tools**
Run `/mcp` in Claude Code. If `cycletime` is listed as failed, reconnect it there. If it is not listed, run `claude plugin list` in a terminal and check that the plugin is installed and enabled. A plugin installed while a session was open is only there after a restart.

**"CycleTime's server could not be started: ..."**
The text after the colon is the reason. It is also in `~/.cycletime/logs/last-start-error.txt`. If it mentions the database, go to [recovery](../troubleshooting/mcp/recovery-checklist.md).

**Another program uses port 47821**
This is not a problem. CycleTime takes a free port instead, and sessions find it by themselves.

## Working

**It is on the wrong project**
A folder is linked to one project. If a folder has no project and there is only one, CycleTime uses that one. If there are several, it asks. Tell Claude which project belongs to this folder, or ask it to create a new one.

**"another session is working on it", but there is no other session**
A task belongs to the session that started it. It is released when that session ends, or after 30 minutes of silence. If you are sure, tell Claude to start the task anyway. It then has to pass a reason, which is kept. With an agent connected over plain HTTP (a team server), your own earlier session never stands in your way: starting the task moves it over.

**"Nothing is ready to start"**
Every open task waits for something. The answer lists what. Often a task is marked as blocked and nobody has lifted it: tell Claude "DS-5 can go on now".

**A task was deleted by mistake**
Ask Claude to list the deleted tasks and restore the one you want. If its parent was deleted too, restore the parent first. A restored project comes back without its tasks; restore those as well.

**Claude Code asks for permission all the time**
That is Claude Code's own check for tools it does not know. [How to allow them](../../../plugin/README.md#permission-questions).

## Dashboard

**"This sign-in link has been used or has expired"**
A link works once and for five minutes. Run `~/.cycletime/bin/cycletime dashboard` or `/cycletime:dashboard` again. After signing in, the browser stays signed in for seven days.

**The link does not open on another computer**
The server only accepts connections from the machine it runs on. If you work over SSH, forward the port that `cycletime status` shows and open the link on your side:

```bash
ssh -L 47821:127.0.0.1:47821 you@your-server
```

## Still stuck

Open an [issue](https://github.com/spiralhouse/cycletime/issues) with the output of `cycletime version` and `cycletime status`, your system, and the last lines of the log. Read the log before you post it: it can contain folder names and task titles. Never post the file `~/.cycletime/token`.
