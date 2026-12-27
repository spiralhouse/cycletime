---
description: Do the next CycleTime task, or resume the one in progress
disable-model-invocation: true
argument-hint: "[project]"
allowed-tools: mcp__plugin_cycletime_cycletime__session_get_next_task mcp__plugin_cycletime_cycletime__project_get_status mcp__plugin_cycletime_cycletime__issue_get_issue mcp__plugin_cycletime_cycletime__issue_start_issue mcp__plugin_cycletime_cycletime__issue_complete_issue mcp__plugin_cycletime_cycletime__issue_block_issue
---

1. Call `session_get_next_task`, with project "$ARGUMENTS" if that is not empty. It also claims the task.
2. Say in one line which task it is and why it comes next, then do it.
3. Once the work is done and checked, call `issue_complete_issue`. If you cannot finish, call `issue_block_issue` with the reason. Never mark a task done that is not.
4. Say what was done and what comes next, then stop.

If nothing is ready, say what everything is waiting for. If this folder has no project, offer to plan one with `/cycletime:plan`.
