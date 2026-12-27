---
description: Turns a goal or spec into ordered, linked tasks in CycleTime. Use when asked to plan or break down work of more than a few steps.
argument-hint: "<goal, or a file that describes it>"
allowed-tools: mcp__plugin_cycletime_cycletime__project_list_projects mcp__plugin_cycletime_cycletime__project_get_status mcp__plugin_cycletime_cycletime__issue_list_issues mcp__plugin_cycletime_cycletime__issue_get_issue
---

Plan this goal: $ARGUMENTS

1. Read what it refers to and look at the code it touches. Ask only what you cannot find out and what would change the plan.
2. Call `project_get_status`. Add to the project that is there; call `project_create_project` only if this folder has none.
3. Split the goal into tasks that one session can finish and check. Give each a title that starts with a verb and a description with enough to do it without this conversation: what, where, and how to tell it is done.
4. Set `blockedBy` only where a task truly cannot start before another is done. Put the rest in the order you would do them.
5. Create everything with one `issue_create_issue_hierarchy` call, using `ref` to link the tasks.
6. Show the result as a short list with keys and blockers, and name the first task. Do not start it unless asked.
