---
title: "Restore deleted projects and tasks"
type: guide
domain: [operations, recovery]
description: "Get back a task or project that was deleted by mistake, and what to do when a backup is needed instead"
dependencies: []
related: [../../architecture/decisions/ADR-008-soft-deletion-pattern.md, ../troubleshooting/mcp/recovery-checklist.md, ../../reference/mcp-tools.md]
keywords: [delete, restore, undelete, soft-deletion, recovery]
estimated_time: 5 minutes
difficulty: beginner
last_updated: 2026-12-28
---

# Restore deleted projects and tasks

Deleting hides a project or task. It stays in the database and can be restored. It can be restored for 30 days. After that, a daily clean-up removes it for good. You can choose from 1 to 365 days on the Settings page. The clean-up also runs whenever the server starts. `RETENTION_PERIOD`, for example `P90D`, changes the 30 days for whoever chose nothing; the server refuses to start with more than 365 days instead of keeping items for a shorter time. A server started with `RETENTION_ENABLE_AUTO_PURGE=false` removes nothing.

You can ask Claude in your own words. The tools it uses are named here, for checking or for scripts.

## A task

"Show the deleted tasks and restore the one about the confirmation email."

| Step | Tool | Arguments |
|---|---|---|
| Find it | `issue_list_deleted_issues` | |
| Restore it | `issue_restore_issue` | `{"id": "DS-4"}` |

It comes back with its status and with what it waits for.

Deleting a task also deletes its subtasks. Restoring does not bring them back by itself. Restore the parent first and then each subtask. The other way round is refused:

```
Cannot restore issue ... - parent ... is still deleted. Restore parent issue first before restoring this child issue.
```

## A project

"Restore the project Demo shop with all its tasks."

| Step | Tool | Arguments |
|---|---|---|
| Find it | `project_list_projects` | `{"deleted": true}` |
| Restore it | `project_restore_project` | `{"project": "DS"}` |

The tasks that were deleted together with the project come back with it, and the answer says how many. Tasks you had deleted on purpose before stay deleted. To get one of those back, list them with `issue_list_deleted_issues` and restore it as above.

If much was deleted one task at a time, a [backup](../troubleshooting/mcp/recovery-checklist.md#4-put-a-backup-back) from before the deletion may be easier. It brings back everything, in all projects, as it was then. What you did after it is lost.

## Changes other than deleting

There is no undo for an edited title or a changed order. Change it back, or use a backup.
