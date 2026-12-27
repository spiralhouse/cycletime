---
title: "MCP resources"
type: reference
domain: [api, mcp]
description: "The read-only addresses CycleTime offers over MCP next to its tools"
dependencies: [../../concepts/mcp/mcp-protocol-concepts.md]
related: [../mcp-tools.md, rest-api-reference.md, ../../guides/troubleshooting/mcp/error-codes.md]
keywords: [mcp, resources, uri]
last_updated: 2026-12-27
---

# MCP resources

A client can read these addresses with `resources/read`. They change nothing. For work with Claude Code, use the [tools](../mcp-tools.md): they answer shorter and know the project of the folder.

| Address | Content |
|---|---|
| `cycletime://projects` | All projects |
| `cycletime://projects/{id}` | One project |
| `cycletime://issues` | All issues of all projects |
| `cycletime://issues/{id}` | One issue |
| `cycletime://sessions` | All MCP sessions |
| `cycletime://sessions/active` | Sessions that are not closed |
| `cycletime://sessions/{id}` | One session |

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
      "issues": ["5b308413-5a29-44ee-94ec-d740b35f07bd"],
      "issueCount": 1,
      "createdAt": "2026-12-27T22:22:59.508074Z",
      "updatedAt": "2026-12-27T22:22:59.508074Z",
      "key": "DS"
    }
  ],
  "totalCount": 1
}
```

An address that does not exist gives the error `-32000`, `Resource not found: ...`.
