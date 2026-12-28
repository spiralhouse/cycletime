---
title: "Dashboard REST API"
type: reference
domain: [api, dashboard]
description: "Three read-only calls that return projects, the tree of tasks in a project, and the subtasks of a story as JSON, a page at a time"
dependencies: []
related: [rest-api-reference.md, ../../concepts/dashboard/dashboard-architecture-concept.md]
keywords: [api, rest, dashboard, hierarchy, statistics]
last_updated: 2026-12-28
---

# Dashboard REST API

Three calls to read a project. To change something, use the [REST API](rest-api-reference.md). The dashboard pages do not use these calls.

| Call | Returns |
|---|---|
| `GET /api/v1/dashboard` | Projects |
| `GET /api/v1/dashboard/projects/{id}` | One project with its tree of tasks and totals |
| `GET /api/v1/dashboard/stories/{id}/subtasks` | The subtasks of one story |

`{id}` is the UUID, not a key such as `SHOP-1`. Nothing is cached: each answer is read from the database.

Every call needs the access token:

```bash
TOKEN=$(cat ~/.cycletime/token)
curl -H "Authorization: Bearer $TOKEN" http://127.0.0.1:47821/api/v1/dashboard
```

`cycletime status` shows the address if it is not this one.

## Pages

Each call takes `offset` and `limit` and returns 100 entries at most. The two calls that answer with a list give the total in the `X-Total-Count` header and, when there is more, the next address in the `Link` header. The tree of a project says it in `page`: `offset`, `limit`, `total` and `next`. The tree holds those issues and their parents; `statistics` count all of them. Issues carry no description here (`GET /api/v1/projects/{projectId}/issues/{issueId}` gives it), and the list of projects shows the first 200 characters of one.

## All projects

```json
[
  {
    "id": "eb54df43-388d-4c66-9e07-bae410ac70d7",
    "name": "Shop",
    "description": null,
    "status": "ACTIVE",
    "issueCount": 5,
    "createdAt": "2026-12-28T03:05:46.347158Z",
    "updatedAt": "2026-12-28T03:05:46.347158Z"
  }
]
```

`issueCount` counts everything in the project, epics and subtasks included.

## One project

Shortened:

```json
{
  "project": { "id": "eb54df43-388d-4c66-9e07-bae410ac70d7", "name": "Shop", "issueCount": 5 },
  "epics": [
    {
      "issue": { "title": "Orders", "type": "EPIC", "status": "BACKLOG" },
      "children": [
        {
          "issue": { "title": "Table", "type": "STORY", "status": "BACKLOG" },
          "children": [
            { "issue": { "title": "Index", "type": "SUBTASK", "status": "BACKLOG", "estimate": 3 } }
          ]
        }
      ]
    }
  ],
  "orphanedStories": [
    { "issue": { "title": "Alone", "type": "STORY", "status": "BACKLOG" } }
  ],
  "statistics": {
    "totalIssues": 5,
    "epicCount": 1,
    "storyCount": 3,
    "subtaskCount": 1,
    "orphanedStoryCount": 1,
    "totalEstimatePoints": 3
  }
}
```

- `project` has the same fields as in the list.
- `children` is left out when there are none.
- `orphanedStories` are the stories that belong to no epic. That is allowed and not an error.

## Subtasks of a story

A list of issues. Each issue, here and in the tree, has these fields:

```json
[
  {
    "id": "9e7dee0f-9b71-44ed-a09a-68b4f2ab79e0",
    "title": "Index",
    "description": null,
    "type": "SUBTASK",
    "status": "BACKLOG",
    "parentId": "229abad8-4af3-4693-a4d6-7be4b47e7d6e",
    "projectId": "eb54df43-388d-4c66-9e07-bae410ac70d7",
    "estimate": 3,
    "assigneeId": null,
    "createdAt": "2026-12-28T03:05:46.535383Z",
    "updatedAt": "2026-12-28T03:05:46.535674Z"
  }
]
```

## Errors

| Status | When |
|---|---|
| 400 | The id is not a UUID |
| 401 | The token is missing or wrong |
| 404 | There is no such project, or the id is not that of a story |

```json
{
  "error": "Project not found",
  "details": "Project not found: 550e8400-e29b-41d4-a716-446655440000",
  "timestamp": "2026-12-28T03:05:47.581487318Z"
}
```

A 401 has only the field `error`.
