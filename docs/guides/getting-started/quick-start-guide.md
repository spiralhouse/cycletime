---
title: "Your first project"
type: guide
domain: [getting-started]
description: "Plan a small project with CycleTime, work through it over several sessions, and see what happens at each step"
dependencies: [installation-guide.md]
related: [troubleshooting.md, ../../reference/next-task.md, ../../reference/mcp-tools.md, ../sync.md]
keywords: [first-project, quick-start, plan, next-task, sessions, blocked]
estimated_time: 10 minutes
difficulty: beginner
last_updated: 2026-12-27
---

# Your first project

This page follows one small plan from the goal to the last task. It assumes the plugin is [installed](installation-guide.md). Claude words its answers differently each time; the task data shown here is real output from CycleTime.

## 1. Plan

Open Claude Code in the folder of your project and type:

```
/cycletime:plan add ordering to the shop: orders table, endpoint, checkout page, confirmation email. Also fix the typo in the footer.
```

The goal can also be a file: `/cycletime:plan docs/checkout-spec.md`.

Claude looks at your code, may ask a question, and then creates the project and its tasks. Claude Code asks for your permission first. The result for this goal could be:

| Key | Task | Waits for | Priority |
|---|---|---|---|
| DS-1 | Create the orders table | | |
| DS-2 | Add an endpoint that places an order | DS-1 | |
| DS-3 | Build the checkout page | DS-2 | high |
| DS-4 | Send a confirmation email | DS-2 | |
| DS-5 | Fix the typo in the footer | | low |

Read the list before you go on. If a task is missing, too big or in the wrong order, say so: "split DS-3", "DS-4 does not need the endpoint", "make DS-5 urgent".

The project is now linked to this folder. Every later session in this folder uses it without being told.

## 2. Take the next task

```
/cycletime:next
```

CycleTime answers Claude with one task:

```json
{
  "task": {"key": "DS-1", "title": "Create the orders table", "status": "backlog"},
  "why": "high because DS-3 is waiting for it",
  "ready": 2,
  "done": "0/5"
}
```

Two tasks are ready: DS-1 and DS-5. DS-1 comes first because the checkout page is urgent and cannot start without it. [The rule](../../reference/next-task.md) is always the same.

Claude does the task and marks it done. CycleTime answers with what that unblocked, here DS-2, and with the task that comes next.

## 3. Stop and come back

Close the session whenever you like, also in the middle of a task. Every change is on disk before Claude hears that it worked.

In the next session, type `/cycletime:next`, or ask "where were we?". A task that was started and not finished is offered again before anything new.

## 4. When something is stuck

Tell Claude: "DS-5 is waiting for the new logo". The task is marked as blocked with that reason and is skipped until you say it can go on.

If nothing is ready, CycleTime says what each task waits for:

```json
{
  "message": "Nothing is ready to start; see waiting",
  "done": "1/5",
  "waiting": [
    {"key": "DS-2", "title": "Add an endpoint that places an order", "because": "another session is working on it"},
    {"key": "DS-3", "title": "Build the checkout page", "waitsFor": ["DS-2"]},
    {"key": "DS-5", "title": "Fix the typo in the footer", "because": "marked blocked: waiting for the new logo"}
  ]
}
```

CycleTime refuses to complete a task whose blockers are open. Claude can override that, but has to give a reason.

## 5. Work in two windows

Open a second Claude Code session in the same folder and type `/cycletime:next` there as well. It gets a different task. If a session goes silent for 30 minutes, its task is offered to others again.

CycleTime keeps two sessions off the same task. It does not keep them off the same files; use git worktrees or branches for that. A worktree is a different folder, so tell Claude there once which project to use.

## 6. Look at it

```
/cycletime:status
/cycletime:dashboard
```

The first gives a short summary in the session. The second opens the plan in your browser.

## An existing project

It works the same way. Start with the work you want to do next, not with everything that is still open. If the tasks are already in Linear or GitHub Issues, [connect them](../sync.md) instead of typing them again.

## More

- [Troubleshooting](troubleshooting.md)
- [All tools Claude can use](../../reference/mcp-tools.md)
- [Limits](../../reference/limitations.md)
