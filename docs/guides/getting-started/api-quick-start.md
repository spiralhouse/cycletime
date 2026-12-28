---
title: "REST API quick start"
type: guide
domain: [api, getting-started]
description: "Call the REST API of a local CycleTime server with curl: address, token, projects and issues"
dependencies: [installation-guide.md]
related: [../../reference/api/rest-api-reference.md, ../development/api-best-practices.md]
keywords: [api, rest, curl, token, quick-start]
last_updated: 2026-12-27
---

# REST API quick start

Claude Code uses the [MCP tools](../../reference/mcp-tools.md), not this API. Use the API for your own scripts.

## Address and token

Every call except `/health` needs the token. The server must be running; `cycletime status` shows its address.

```bash
CYCLETIME_URL=http://127.0.0.1:47821
api() {
  curl -sS -H "Authorization: Bearer $(cat ~/.cycletime/token)" -H 'Content-Type: application/json' "$@"
}

api "$CYCLETIME_URL/api/v1"
```

## Create a project and an issue

```bash
api "$CYCLETIME_URL/api/v1/projects" -d '{"name": "Demo shop", "description": "A small online shop"}'
```

```json
{
    "id": "2d4b9ca0-3a21-4190-86ef-e0d516577479",
    "name": "Demo shop",
    "description": "A small online shop",
    "status": "active",
    "issueIds": [],
    "createdAt": "2026-12-27T22:28:53.178945967Z",
    "updatedAt": "2026-12-27T22:28:53.178945967Z"
}
```

Use the `id` from the answer:

```bash
PROJECT=2d4b9ca0-3a21-4190-86ef-e0d516577479
api "$CYCLETIME_URL/api/v1/projects/$PROJECT/issues" \
  -d '{"title": "Create the orders table", "type": "STORY", "estimate": 3}'
api "$CYCLETIME_URL/api/v1/projects/$PROJECT/issues"
```

`type` is `EPIC`, `STORY` or `SUBTASK`. `description`, `parentId`, `estimate` and `assignee` are optional. A new issue starts as `BACKLOG`.

## Change the status

```bash
ISSUE=25ef4666-b23c-4447-a120-31cec00dc0bf
api "$CYCLETIME_URL/api/v1/projects/$PROJECT/issues/$ISSUE/status" -d '{"status": "TODO"}'
```

The status moves one step at a time. `BACKLOG` cannot go straight to `IN_PROGRESS`:

```json
{
    "error": "Invalid status transition",
    "details": "Cannot transition from BACKLOG to IN_PROGRESS",
    "timestamp": "2026-12-27T22:28:53.683026582Z"
}
```

## Errors

| Status | Meaning |
|---|---|
| `400` | The request is wrong. `error` says why. |
| `401` | The token is missing or wrong |
| `403` | The request was addressed to a host name the server does not accept |
| `404` | There is no such project or issue |
| `409` | The change breaks a rule |

The server describes the API at `/openapi.yaml`, an OpenAPI file that a browser shows as text and API tools can read. Open the dashboard first, so that your browser is signed in. The full list of calls is in the [REST API reference](../../reference/api/rest-api-reference.md).
