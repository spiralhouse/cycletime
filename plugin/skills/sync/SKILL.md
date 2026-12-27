---
description: Sync CycleTime with Linear or GitHub Issues
disable-model-invocation: true
argument-hint: "[linear | github]"
allowed-tools: mcp__plugin_cycletime_cycletime__sync_status mcp__plugin_cycletime_cycletime__project_get_status
---

1. Call `sync_status`. If this project is already connected, call `sync_now` and report in a few lines what changed on each side, and any conflicts or problems.
2. If not, connect it ($ARGUMENTS). Find the target: the GitHub `owner/repo` (the git remote usually tells) or the Linear team key.
   - If no key is stored, ask the person to run `~/.cycletime/bin/cycletime connect github` (or `connect linear`) in their own terminal and paste the key there. Never ask for a key in this chat.
   - Call `sync_connect` with `preview: true` and show what it would do. Call it with `preview: false` only after a yes.
3. For a conflict, show both values and ask which to keep, then call `sync_resolve_conflict`. Pass `confirm_deletions: true` only after the person agreed to the deletions it lists.
