---
title: "MCP resources"
type: reference
domain: [api, mcp]
description: "The read-only addresses CycleTime offers over MCP next to its tools"
dependencies: [../../concepts/mcp/mcp-protocol-concepts.md]
related: [../mcp-tools.md, rest-api-reference.md, ../../guides/troubleshooting/mcp/error-codes.md]
keywords: [mcp, resources, uri]
last_updated: 2026-12-28
---

# MCP resources

A client can read these addresses with `resources/read`. They change nothing. For work with Claude Code, use the [tools](../mcp-tools.md): they answer shorter and know the project of the folder.

| Address | Content |
|---|---|
| `cycletime://projects` | Projects, a page at a time, without their issue ids |
| `cycletime://projects/{id}` | One project, with the first 100 issue ids |
| `cycletime://issues` | Issues of all projects, a page at a time, without descriptions |
| `cycletime://issues/{id}` | One issue in full |
| `cycletime://sessions` | MCP sessions, a page at a time, without their context |
| `cycletime://sessions/active` | Sessions that are not closed, the same way |
| `cycletime://sessions/{id}` | One session in full |

## Pages

A list holds 100 entries at most. `totalCount` says how many there are, and `next` is the address of the following page; it is absent on the last one. `one` says how to read an entry in full. The lists take `offset` and `limit`, and `cycletime://issues` also takes `project=<id>`:

```text
cycletime://issues?project=129db50d-b16a-4ba4-97b8-4a61ce4e4e46&offset=100
```

A list shows only the first 200 characters of a project's description or of a task's `blockedReason`, ending in `...` when there is more.

`{id}` is the long id of the entry, not a key like `DS-1`.

## Example

```json
{"jsonrpc": "2.0", "id": 1, "method": "resources/read", "params": {"uri": "cycletime://projects"}}
```

The text of the answer is JSON:

```json
{
  "projects": [
    {
      "id": "129db50d-b16a-4ba4-97b8-4a61ce4e4e46",
      "name": "Demo shop",
      "description": "A small online shop",
      "status": "ACTIVE",
      "issueCount": 1,
      "createdAt": "2026-12-27T22:22:59.508074Z",
      "updatedAt": "2026-12-27T22:22:59.508074Z",
      "key": "DS"
    }
  ],
  "totalCount": 1,
  "offset": 0,
  "one": "cycletime://projects/{id} gives one project with its description"
}
```

An address that does not exist gives the error `-32000`, `Resource not found: ...`.
