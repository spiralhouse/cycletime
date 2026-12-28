---
title: "The next-task rule"
type: reference
domain: [mcp, tasks]
description: "How CycleTime decides which task to work on next, who holds a task, and what blocks it"
dependencies: []
related: [mcp-tools.md, ../architecture/decisions/ADR-010-launch-architecture.md]
keywords: [next-task, ready, blocked-by, priority, claim, dependencies]
last_updated: 2026-12-28
---

# The next-task rule

When an agent asks what to do next (`session_get_next_task`), CycleTime applies the rule
below to the project of the folder the agent works in. The same data always gives the same
answer.

## When a task is ready

A task is ready when all of these hold:

- it has no subtasks of its own (you work on the subtasks, not on their parent);
- its status is backlog, to do or in progress;
- it is not marked blocked;
- every task it is blocked by is done or canceled;
- the same is true of its parent, and the parent's parent: they are not marked blocked or
  canceled, and their blockers are finished.

## Which ready task comes first

1. A task you already have in progress. Finish it before starting something new.
2. A task that was interrupted: the session holding it ended, died or went quiet before
   finishing. The answer says so.
3. The most urgent one: urgent, high, medium, low, none. A task also counts as being as
   urgent as the most urgent unfinished task that is waiting for it, so the groundwork for
   something urgent is done first.
4. Position in the project: tasks with an explicit `position` first (lowest first), then the
   rest in the order they were created.

Among several tasks of the same kind (1 or 2), urgency and position decide. The answer says
why the task was chosen, and names tasks other sessions are working on. If nothing is ready, it lists what each unfinished
task is waiting for.

## Who holds a task

- Asking for the next task reserves it for your session. Starting a task does too.
- Another session is not offered a task you hold, and `ready` is not shown for it.
- The preview of the next task that comes back when you finish one reserves nothing.
- Nobody else can change the status of a task you hold, delete it or its parent, or block it to free it: not another
  session, the dashboard or the REST API. They can take it over only with force and a reason,
  and that is written into the task's description. The dashboard asks for the reason when
  a move is refused for this.
- On a team server the refusal names the person to their teammates: "Ann is working on it
  (Claude Code, since 5 min)" or "Ann started it on the dashboard 5 min ago". A session of your
  own is "another session of yours". On your own machine nobody is named. The note in the
  description never has a name, because a tracker may show it to people outside the team.
- A task you start on the dashboard is held for you in the same way, and your own agent is told
  that it was started there.
- An agent connected over plain HTTP, without the plugin, cannot say when its session is over. So
  what your own such session holds does not refuse your other sessions: starting or finishing the
  task moves it there, and the answer says so. The earlier session is told when it next touches the
  task, and changes nothing unless it starts the task again. Asking for the next task still does not
  hand it out; the answer says to start it if that session is over. Teammates are refused as above.
- When the server ends a session itself (a person holds too many, or signs out everywhere), its
  tasks are offered to that person first. Others wait until the hold would have run out.
- A reservation ends when you finish, block or release the task, or when your session ends or
  dies. On your own machine a session that is alive keeps its tasks, however long it is
  silent. On a team server without a heartbeat it lapses after 30 silent minutes.

## Which project

A folder belongs to the project it was linked to: `project_create_project` links the folder
you are in, and `project_link_folder` links it to an existing project. Subfolders and git
worktrees count as the same folder. In a folder that is not linked, tools ask you to link it
or to name a project; they never assume another folder's project.

## "Blocked by"

There is one relationship between tasks besides parent and subtask: **A is blocked by B**
means A cannot start until B is done or canceled.

CycleTime refuses anything that would make a task wait for itself, including through
parents: a task cannot be blocked by its own parent or subtask, directly or through other
tasks.

Finishing a task whose blockers are still open is refused unless you force it and say why;
the reason is added to the task's description.

## Parents

A parent goes in progress when one of its subtasks starts, is done when its last subtask is
finished, and opens again when a subtask is added or reopened.
