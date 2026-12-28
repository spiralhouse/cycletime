---
title: "MCP tools"
type: reference
domain: [mcp]
description: "The tools CycleTime gives an agent, with their arguments"
dependencies: []
related: [next-task.md]
keywords: [mcp, tools, issues, projects, next-task]
last_updated: 2026-12-28
---

# MCP tools

Conventions:

- `id`, `parent`, `blockedBy` and `by` take an issue key such as `ACME-12`, or an id.
- `project` takes a project key, name or id. Leave it out to use the project the folder is
  linked to.
- `type`: epic, story, subtask (default: one level below the parent, else story).
- `priority`: urgent, high, medium, low, none.
- `status`: backlog, todo, in_progress, in_review, done, canceled.
- An argument a tool does not know is refused. A refusal comes back as a tool result marked
  `isError`, with what to do about it.
- Answers are compact JSON; empty fields are left out.

`*` marks a required argument.

## Working

| Tool | Arguments | What it does |
|------|-----------|--------------|
| `session_get_next_task` | project | The task to work on now, reserved for this session ([rule](next-task.md)) |
| `issue_start_issue` | id*, force, reason | Marks the task in progress and yours |
| `issue_complete_issue` | id*, force, reason | Marks it done; answers with what it unblocked and a preview of the next task |
| `issue_block_issue` | id*, reason, by[] | Marks it stuck: a reason, or the tasks that must finish first |
| `issue_unblock_issue` | id*, by[] | Lifts the block, or removes those blockers |
| `issue_set_priority` | id*, priority* | Prioritises a task |

## Planning and reading

| Tool | Arguments | What it does |
|------|-----------|--------------|
| `issue_create_issue` | title*, project, description, type, parent, priority, estimate, assignee, labels[], position, blockedBy[] | Adds one task |
| `issue_create_issue_hierarchy` | items[]*, project | Adds many tasks at once, all or nothing |
| `issue_get_issue` | id*, includeDeleted, offset | One issue in full; its subtasks and links 100 at a time, with their totals |
| `issue_list_issues` | project, status, type, priority, assignee, parent, label, text, ready, includeDeleted, limit, cursor | Tasks in project order: 25 by default, 100 at most, with the total when that is not all |
| `issue_update_issue` | id*, title, description, status, priority, estimate, assignee, parent, position, labels[], addBlockedBy[], removeBlockedBy[], force, reason | Changes any field; an empty string clears description, assignee, parent, estimate or position; status todo reopens |

Each item of `issue_create_issue_hierarchy` has `title*` and optionally `ref`, `parent`,
`blockedBy[]`, `priority`, `description`, `type`, `estimate`, `assignee`, `labels[]`.
`parent` and `blockedBy` may name another item's `ref` or an existing issue. Items are
numbered, and so ordered, as given.

```json
{"items": [
  {"ref": "schema", "title": "Design the schema"},
  {"ref": "api", "title": "Build the API", "blockedBy": ["schema"]}
]}
```

Lists never hold more than a page. Where one is cut, a `...Total` field beside it says how
many there are (`unblockedTotal`, `childrenTotal`, `blockedByTotal` and so on). Lists carry
no descriptions; `issue_get_issue` gives one task in full. What is next, the order and
what blocks what are worked out over all tasks, however many are shown.

A description takes 65,536 characters at most, a reason 2,000, a title 255 and a label 100,
with 50 labels a task. A longer one is refused and nothing is changed
([details](api/rest-api-reference.md#text-limits)).

A list shows only the first 200 characters of a block reason, ending in `...` when there is
more; `issue_get_issue` and the next-task answer give it whole.

## Projects

| Tool | Arguments | What it does |
|------|-----------|--------------|
| `project_create_project` | name*, description, key | New project, linked to this folder |
| `project_link_folder` | project* | Links this folder to an existing project |
| `project_get_status` | project | Progress, what is in progress or blocked, and what is next; reserves nothing |
| `project_get_project` | project, includeDeleted | One project |
| `project_list_projects` | deleted, includeDeleted, offset | Projects, 100 at a time, with the total when that is not all |
| `project_update_project` | project*, name, description, status | Rename, describe, archive or complete |

## Deleting and restoring

Deleted items can be restored for 30 days.

| Tool | Arguments | What it does |
|------|-----------|--------------|
| `issue_delete_issue` | id* | Deletes an issue and its subtasks |
| `issue_restore_issue` | id* | Restores one issue; its project and parent must not be deleted |
| `issue_list_deleted_issues` | project, offset | Deleted issues, 100 at a time, with the total when that is not all |
| `project_delete_project` | project* | Deletes a project and its issues |
| `project_restore_project` | project* | Restores a project and the issues deleted with it |
