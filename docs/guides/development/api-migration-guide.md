---
title: "API Migration Guide"
type: guide
domain: [api, development, migration]
description: "From the removed /api addresses to /api/v1: what replaces each of them"
dependencies: []
related: [../../reference/api/rest-api-reference.md, api-best-practices.md]
keywords: [api, migration, versioning, breaking-changes]
last_updated: 2026-12-28
---

# API Migration Guide - v1

The REST API lives under `/api/v1`. The earlier addresses without a version are gone: `/api/projects`,
`/api/issues` and `/api/workflows` answer 404. The tables below say what replaces each of them.

## What Changed

- Every address starts with `/api/v1`.
- Issues are always addressed through their project. There is no `/api/v1/issues`.
- The project of a new issue comes from the address, not from the body.
- A workflow template is chosen with `?template=`, not with a part of the path.
- Every request needs an access token, except `/health`.

## Addresses

### Projects

| Before | Now |
|---|---|
| `POST /api/projects` | `POST /api/v1/projects` |
| `GET /api/projects` | `GET /api/v1/projects` |
| `GET /api/projects/{id}` | `GET /api/v1/projects/{id}` |
| `PUT /api/projects/{id}` | `PUT /api/v1/projects/{id}` |
| `DELETE /api/projects/{id}` | `DELETE /api/v1/projects/{id}` |

### Issues

| Before | Now |
|---|---|
| `POST /api/issues` | `POST /api/v1/projects/{projectId}/issues` |
| `GET /api/issues` | `GET /api/v1/projects/{projectId}/issues` |
| `GET /api/issues/{id}` | `GET /api/v1/projects/{projectId}/issues/{issueId}` |
| `PUT /api/issues/{id}` | `PUT /api/v1/projects/{projectId}/issues/{issueId}` |
| `DELETE /api/issues/{id}` | `DELETE /api/v1/projects/{projectId}/issues/{issueId}` |
| `POST /api/issues/{id}/status` | `POST /api/v1/projects/{projectId}/issues/{issueId}/status` |
| `GET /api/issues/{id}/hierarchy` | `GET /api/v1/projects/{projectId}/issues/{issueId}/hierarchy` |

`PUT` changes the title, description, estimate and assignee. The status has its own address, because
changing it follows rules: a task that waits for others or that somebody else holds is refused, unless
you send `"force": true` with a `"reason"`.

```http
POST /api/v1/projects/{projectId}/issues/{issueId}/status

{"status": "TODO"}
```

A new issue starts in `BACKLOG` and goes through `TODO` to `IN_PROGRESS`. A step that is not allowed
answers 422.

### Workflows

| Before | Now |
|---|---|
| `POST /api/workflows` | `POST /api/v1/workflows` |
| `GET /api/workflows` | `GET /api/v1/workflows` |
| `GET`, `PUT`, `DELETE /api/workflows/{id}` | The same at `/api/v1/workflows/{id}` |
| `POST /api/workflows/default` | `POST /api/v1/workflows?template=default` |
| `POST /api/workflows/bug` | `POST /api/v1/workflows?template=bug` |
| `POST /api/workflows/feature` | `POST /api/v1/workflows?template=feature` |
| `POST /api/workflows/{id}/validate-transition` | `POST /api/v1/workflows/{id}/transitions/validation` |

A template creates a workflow, so it is a `POST`. Without a template, send the workflow itself:

```json
{
  "name": "Sprint",
  "initialStatus": "TODO",
  "allowedStatuses": ["TODO", "IN_PROGRESS", "DONE"]
}
```

The body for `transitions/validation` is `{"fromStatus": "TODO", "toStatus": "IN_PROGRESS"}`.

### Without an Address

- **Sessions.** The REST API has none. An agent's session belongs to [MCP](../../concepts/mcp/mcp-protocol-concepts.md).
- **Health.** `GET /health`, with no version and no token.

## Errors

Every error has the same form:

```json
{
  "error": "Project not found",
  "details": "...",
  "timestamp": "2026-12-28T10:30:00Z"
}
```

`error` is a short text, `details` may be missing. The
[REST API reference](../../reference/api/rest-api-reference.md) lists the status codes.

## Example

```bash
TOKEN=$(cat ~/.cycletime/token)
API=http://127.0.0.1:47821/api/v1

PROJECT=$(curl -s "$API/projects" -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"name": "My project"}' | jq -r .id)

curl -s "$API/projects/$PROJECT/issues" -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"title": "First task", "type": "STORY"}'
```

## See Also

- [REST API reference](../../reference/api/rest-api-reference.md)
- [API best practices](api-best-practices.md)
- [OpenAPI specification](../../../src/main/resources/openapi/documentation.yaml), also served by a running server at `/openapi.yaml`
