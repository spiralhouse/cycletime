# CycleTime

CycleTime keeps the plan for your project so that Claude Code does not have to remember it.

Claude Code starts every session without knowing what the last one did. On a small job that is fine. On a job of thirty tasks over many sessions, you end up explaining again what is done, what is next and what has to wait.

CycleTime stores the tasks, their order and what blocks what in a small database on your machine. At the start of a session Claude asks it what to do next and gets one task and the reason for it. You can open the same plan in a browser.

> **Not released yet.** The install command below works once the first plugin release is published. Until then you can [build it yourself](#build-it-yourself). Commands and tools may still change.

## Install

You need Claude Code on macOS or Linux. On Windows, use WSL.

```bash
claude plugin install cycletime --marketplace spiralhouse/cycletime
```

Then start a new Claude Code session. The first session downloads the CycleTime program for your machine and checks it against a checksum. There is nothing to configure, and you need no account, Java, Node or Docker.

[Installation guide](docs/guides/getting-started/installation-guide.md): requirements, updates, moving to another machine, removal.

## Your first session

Open Claude Code in your project folder.

1. **Plan.** Type `/cycletime:plan add a checkout page to the shop`. You can also name a file that describes the work. Claude reads your code, splits the goal into tasks and links the ones that depend on each other. Claude Code asks you before it creates anything.
2. **Work.** Type `/cycletime:next`. Claude takes the next task, says why it comes next, does it and marks it done.
3. **Come back.** Close the session. Tomorrow, or in another window, type `/cycletime:next` again. Claude goes on from where the plan stands.

| Command | What it does |
|---|---|
| `/cycletime:plan <goal>` | Turns a goal or a file into ordered, linked tasks |
| `/cycletime:next` | Takes the next task and does it |
| `/cycletime:status` | Shows what is done, in progress and blocked |
| `/cycletime:dashboard` | Opens the plan in your browser |
| `/cycletime:sync` | Connects Linear or GitHub Issues |

You can also just ask, for example "what should I work on next?" or "the login task has to wait for the database one".

[Your first project](docs/guides/getting-started/quick-start-guide.md) walks through one plan from start to finish.

## How it picks the next task

A task is ready when it is not finished, not marked as blocked, and everything it waits for is done. Among the ready tasks, the order is:

1. A task this session already started.
2. The most urgent one. A task is as urgent as the most urgent task waiting for it.
3. The one that comes first in the plan.

It never hands you a task that another open session is working on. If nothing is ready, it says what everything is waiting for.

This is a fixed rule, not a guess by the model: the same plan gives the same answer. [The full rule](docs/reference/next-task.md).

## Your data

Everything is in the folder `~/.cycletime` on your machine. The server that Claude Code talks to runs on your machine too and accepts connections only from it. CycleTime sends your tasks nowhere unless you connect Linear or GitHub. What Claude reads from the plan becomes part of your conversation with Claude, like the files it reads.

To make a backup and to put it back:

```bash
~/.cycletime/bin/cycletime backup ~/cycletime-backup.zip
~/.cycletime/bin/cycletime restore ~/cycletime-backup.zip --stop
```

`restore` saves the present data first. CycleTime also makes a backup once a day while it is in use, and keeps the last seven, in `~/.cycletime/backups`. These are on the same disk, so keep a copy somewhere else if the plan matters to you.

## Linear and GitHub Issues

`/cycletime:sync` connects a project to a Linear team or a GitHub repository and keeps both sides in step. It first shows what it would change. If both sides changed the same field, the newer edit wins and the other value is kept, so you can bring it back. [Sync guide](docs/guides/sync.md).

## Teams

Alone, you need no account and no server of your own. A team can run one shared CycleTime server where people sign in with GitHub and see the same plan. [Team server guide](docs/guides/team-server.md).

## What it does not do

- It works with Claude Code. Other MCP clients may work, but we do not test them.
- It does not write your plan without you. A plan is as good as the goal you give and the tasks you accept.
- It does not check that a task marked done is really done. It records what Claude or you say.
- It does not run agents, start sessions or work while you are away.
- It has no time tracking, sprints or reports.
- There is no Windows version. WSL is the way on Windows.

[All limits](docs/reference/limitations.md).

## Remove

```bash
~/.cycletime/bin/cycletime stop
claude plugin uninstall cycletime@spiralhouse
claude plugin marketplace remove spiralhouse
rm -rf ~/.cycletime/bin
```

Your tasks stay in `~/.cycletime`. Delete that folder if you do not want them any more.

## Build it yourself

You need Java 21 and Python 3.

```bash
git clone https://github.com/spiralhouse/cycletime.git
cd cycletime
scripts/build-test-plugin.sh --jar
claude plugin install cycletime --marketplace "$PWD/build/test-plugin"
```

This makes a plugin with the program inside. Nothing is downloaded from a release, and the plugin needs Java 21 to run.

To work on CycleTime, read [CONTRIBUTING.md](CONTRIBUTING.md) and the [development setup](docs/guides/development/development-setup.md). It is written in Kotlin with Ktor, Exposed and H2.

## Documentation

- [Installation](docs/guides/getting-started/installation-guide.md), [first project](docs/guides/getting-started/quick-start-guide.md), [troubleshooting](docs/guides/getting-started/troubleshooting.md)
- [Settings](docs/guides/getting-started/configuration-guide.md), [Docker](docs/operations/deployment-guide.md)
- [MCP tools](docs/reference/mcp-tools.md), [plugin commands and permissions](plugin/README.md)
- [How it is built](docs/architecture/decisions/ADR-010-launch-architecture.md)
- [All documentation](docs/README.md)

Questions and bugs: [GitHub Issues](https://github.com/spiralhouse/cycletime/issues).

## License

[MIT](LICENSE)
