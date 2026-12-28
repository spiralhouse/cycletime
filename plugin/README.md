# CycleTime for Claude Code

Keeps a project's tasks, their order and what blocks what, so that every new Claude Code session knows what to do next.

## Install

In Claude Code:

```
/plugin install cycletime --marketplace spiralhouse/cycletime
```

or in a terminal:

```
claude plugin install cycletime --marketplace spiralhouse/cycletime
```

Then start a new session. The first one downloads the CycleTime program for your machine (about 40 MB) from the GitHub release and checks it against the checksum in this plugin. You can use Claude meanwhile; a CycleTime tool used before the download is done waits for it. You need nothing else: no Java, Node or Docker.

Claude Code older than 2.1.292 does not know the terminal command above. Use `claude plugin marketplace add spiralhouse/cycletime` and then `claude plugin install cycletime@spiralhouse`.

Works on:

- macOS 11 or newer. On Intel Macs there is a limit: the compiler that makes the program, GraalVM Community, has no builds for Intel Macs after 25.0.1. CycleTime itself is still updated there, but the Java runtime inside the program gets no more fixes.
- Linux with glibc 2.31 or newer (x86_64 and arm64), for example Debian 11 and Ubuntu 20.04.

On Alpine and other systems it needs Java 21 or newer.

## Use

| Command | What it does |
|---|---|
| `/cycletime:plan <goal>` | Turns a goal or a spec file into ordered, linked tasks |
| `/cycletime:next` | Takes the next task and does it |
| `/cycletime:status` | Shows what is done, in progress and blocked |
| `/cycletime:dashboard` | Opens the dashboard in the browser |
| `/cycletime:sync` | Connects and syncs Linear or GitHub Issues |

You can also just ask: "what should I work on next?", "finish this task", "the login task is blocked by the database one".

## Permission questions

In auto mode Claude Code judges each tool call itself and rarely asks. In the other modes it asks before it uses a plugin's tool for the first time. A plugin cannot switch that off, and this one does not try to. `/cycletime:next`, `/cycletime:status` and `/cycletime:plan` allow the tools they name while they run, except that planning still asks before it creates anything.

To stop the questions for good, put this in `~/.claude/settings.json`. Deleting still asks:

```json
{
  "permissions": {
    "allow": ["mcp__plugin_cycletime_cycletime__*"],
    "ask": [
      "mcp__plugin_cycletime_cycletime__project_delete_project",
      "mcp__plugin_cycletime_cycletime__issue_delete_issue"
    ]
  }
}
```

## Your data

Everything is in `~/.cycletime` on your machine: tasks in `data/`, backups in `backups/`, the program in `bin/`. The server listens on this machine only. Nothing is sent anywhere unless you connect Linear or GitHub.

The program is also at `~/.cycletime/bin/cycletime` for use in a terminal: `status`, `stop`, `backup`, `restore`, `dashboard`.

## Remove

```
~/.cycletime/bin/cycletime stop
claude plugin uninstall cycletime@spiralhouse
claude plugin marketplace remove spiralhouse
rm -rf ~/.cycletime/bin
```

Your tasks and backups stay in `~/.cycletime`, and a later installation finds them again. To delete them too, delete that folder.
