---
description: Show where the CycleTime project stands
disable-model-invocation: true
argument-hint: "[project]"
allowed-tools: mcp__plugin_cycletime_cycletime__project_get_status mcp__plugin_cycletime_cycletime__project_list_projects mcp__plugin_cycletime_cycletime__issue_list_issues mcp__plugin_cycletime_cycletime__issue_get_issue
---

Call `project_get_status`, with project "$ARGUMENTS" if that is not empty. Answer in at most eight lines: how much is done, what is in progress, what is blocked and by what, what comes next. Do not start any work.
