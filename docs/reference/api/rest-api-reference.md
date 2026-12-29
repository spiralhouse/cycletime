---
title: "REST API Reference"
type: reference
domain: [api, rest]
description: "Complete REST API specification for CycleTime with endpoints, methods, and examples"
dependencies: []
related: [../../guides/getting-started/api-quick-start.md, ../../guides/development/api-best-practices.md]
keywords: [rest, api, endpoints, http, reference]
last_updated: 2026-12-28
---

# REST API Reference

## Overview

The CycleTime CE REST API provides programmatic access to project orchestration and issue management capabilities. This API follows REST Level 2 principles with proper resource-based URLs, HTTP verbs, and status codes.

**Base URL**: `http://127.0.0.1:47821`
**Authentication**: Every call except `/health` needs the access token: `Authorization: Bearer $TOKEN`. For a local server, set `TOKEN=$(cat ~/.cycletime/token)`. `cycletime status` shows the address if it is not the usual one.
**API Version**: `v1`
**Content Type**: `application/json`

## Key Features

### API Design Principles
- **RESTful Resources**: Nested resource hierarchy (`/projects/{id}/issues`)
- **Standard HTTP Methods**: GET, POST, PUT, DELETE with appropriate semantics
- **Consistent Status Codes**: 2xx success, 4xx client errors, 5xx server errors
- **Query Parameters**: Options, such as `?template=` for a new workflow
- **API Versioning**: All endpoints under `/api/v1/` namespace

### Business Domain
- **Hierarchical Issue Management**: Epic → Story → Subtask relationships
- **Workflow Automation**: Customizable status transitions with validation
- **Project Organization**: Isolated project contexts with issue containment
- **Estimation Rules**: Fibonacci sequence (1, 2, 3, 5, 8, 13) for complexity

## System Endpoints

### Health Check
```http
GET /health
```

Says whether the server works. It is the one call that needs no token; without one, `checks` is empty.

**Response Codes**:
- `200 OK` - The server works
- `503 Service Unavailable` - The database cannot be reached

**Response Example** (with a token):
```json
{
  "status": "healthy",
  "service": "cycletime-kotlin",
  "version": "0.8.0-SNAPSHOT",
  "checks": {
    "database": {"status": "healthy", "message": "Connected", "latencyMs": 0},
    "memory": {
      "status": "healthy",
      "message": "Normal usage",
      "details": {"heapUsedMB": "30", "heapMaxMB": "3420", "usagePercent": "0"}
    },
    "mcp": {"status": "healthy", "message": "Active", "details": {"activeSessions": "0"}}
  },
  "timestamp": "2026-12-28T14:57:40.181305632Z"
}
```

`heapUsedMB` is what is occupied now, garbage included. `usagePercent`, which decides the memory
status, is how full the old part of the heap was after Java last collected it.

### API Discovery
```http
GET /api/v1
```

Returns API version information and available resource endpoints for programmatic discovery.

**Response Example**:
```json
{
  "version": "v1",
  "service": "CycleTime",
  "description": "CycleTime CE API",
  "endpoints": {
    "projects": "/api/v1/projects",
    "workflows": "/api/v1/workflows",
    "issues": "/api/v1/projects/{projectId}/issues"
  },
  "documentation": "/openapi.yaml"
}
```

### Not on This Page

- **MCP** has one address, `/mcp`, and its own messages. See [MCP protocol concepts](../../concepts/mcp/mcp-protocol-concepts.md).
- **Settings** are at `/api/v1/settings`. See [Dashboard and settings](../../guides/dashboard/using-the-dashboard.md).

## Project Management

Projects are the top-level containers for organizing issues and work items.

```mermaid
graph LR
    A[Projects] --> B[Issues]
    B --> C[Epics]
    B --> D[Stories]
    B --> E[Subtasks]
    D --> E
```

### Create Project
```http
POST /api/v1/projects
Content-Type: application/json

{
  "name": "Q1 Product Launch",
  "description": "New product features for Q1 2024 release"
}
```

**Validation Rules**:
- Name is required (1-255 characters)
- Description is optional (see [Text limits](#text-limits))

**Response**: `201 Created`
```json
{
  "id": "550e8400-e29b-41d4-a716-446655440001",
  "name": "Q1 Product Launch",
  "description": "New product features for Q1 2024 release",
  "status": "active",
  "issueIds": [],
  "createdAt": "2024-01-01T00:00:00Z",
  "updatedAt": "2024-01-01T00:00:00Z"
}
```

### List Projects
```http
GET /api/v1/projects
```

Returns projects by name, a page at a time (see [Pages](#pages)), with the number of their issues. A list shows the first 200 characters of a description and no issue ids.

**Response**: `200 OK`
```json
{
  "projects": [
    {
      "id": "550e8400-e29b-41d4-a716-446655440001",
      "name": "Q1 Product Launch",
      "description": "New product features for Q1 2024 release",
      "status": "active",
      "issueIds": null,
      "issueCount": 1,
      "createdAt": "2024-01-01T00:00:00Z",
      "updatedAt": "2024-01-01T00:00:00Z"
    }
  ],
  "totalCount": 1,
  "offset": 0,
  "next": null
}
```

### Get Project
```http
GET /api/v1/projects/{id}
```

Retrieves a specific project by ID, with the first 100 issue ids. `issueCount` says how many there are, and `issuesNext` where all of them are listed.

**Path Parameters**:
- `id` (UUID) - Project identifier

**Response**: `200 OK` (same as create response)

**Error Responses**:
- `400 Bad Request` - Invalid UUID format
- `404 Not Found` - Project doesn't exist

### Update Project
```http
PUT /api/v1/projects/{id}
Content-Type: application/json

{
  "name": "Q1 Product Launch - Updated",
  "description": "Updated description with new requirements"
}
```

**Update Behavior**:
- Partial updates supported (null fields ignored)
- With no field, nothing changes

**Response**: `200 OK` (returns updated project)

### Delete Project
```http
DELETE /api/v1/projects/{id}
```

**Delete Rules**:
- Its issues are deleted with it
- A deleted project can be restored for 30 days by default, with the MCP tool `project_restore_project`
- Deleting it again is no error

**Response**: `204 No Content`

**Error Response**:
- `404 Not Found` - There never was such a project

## Issue Management

Issues are work items nested under projects, following a three-tier hierarchy:

```mermaid
graph TD
    A[Epic] -->|contains| B[Story 1]
    A -->|contains| C[Story 2]
    B -->|contains| D[Subtask 1]
    B -->|contains| E[Subtask 2]
    C -->|contains| F[Subtask 3]

    style A fill:#f9f,stroke:#333,stroke-width:2px
    style B fill:#bbf,stroke:#333,stroke-width:2px
    style C fill:#bbf,stroke:#333,stroke-width:2px
    style D fill:#bfb,stroke:#333,stroke-width:2px
    style E fill:#bfb,stroke:#333,stroke-width:2px
    style F fill:#bfb,stroke:#333,stroke-width:2px
```

### Create Issue
```http
POST /api/v1/projects/{projectId}/issues
Content-Type: application/json

{
  "title": "Implement user authentication",
  "description": "Add OAuth2 authentication support",
  "type": "STORY",
  "parentId": null,
  "estimate": 5,
  "assignee": "john.doe@example.com"
}
```

**Path Parameters**:
- `projectId` (UUID) - Parent project ID

**Business Rules**:
- **Epics**: Cannot have estimates or parent issues
- **Stories**: Can have an estimate and an epic as parent
- **Subtasks**: Must have a parent; an estimate is optional
- Estimates must follow Fibonacci: 1, 2, 3, 5, 8, 13
- Initial status is always `BACKLOG`

**Response**: `201 Created`
```json
{
  "id": "550e8400-e29b-41d4-a716-446655440002",
  "projectId": "550e8400-e29b-41d4-a716-446655440001",
  "title": "Implement user authentication",
  "description": "Add OAuth2 authentication support",
  "type": "STORY",
  "status": "BACKLOG",
  "parentId": null,
  "estimate": 5,
  "assignee": "john.doe@example.com",
  "blockedBy": [],
  "createdAt": "2024-01-01T00:00:00Z",
  "updatedAt": "2024-01-01T00:00:00Z"
}
```

**Error Responses**:
- `400 Bad Request` - Validation failure or business rule violation
- `404 Not Found` - Project doesn't exist

### List Project Issues
```http
GET /api/v1/projects/{projectId}/issues
```

Returns the issues of a project in project order, a page at a time (see [Pages](#pages)). A list carries no descriptions; `description` is null. Get one issue to read it.

**Response**: `200 OK`
```json
{
  "issues": [
    {
      "id": "550e8400-e29b-41d4-a716-446655440002",
      "projectId": "550e8400-e29b-41d4-a716-446655440001",
      "title": "Implement user authentication",
      "description": null,
      "type": "STORY",
      "status": "BACKLOG",
      "parentId": null,
      "estimate": 5,
      "assignee": "john.doe@example.com",
      "blockedBy": [],
      "createdAt": "2024-01-01T00:00:00Z",
      "updatedAt": "2024-01-01T00:00:00Z"
    }
  ],
  "totalCount": 1,
  "offset": 0,
  "next": null
}
```

### Get Issue
```http
GET /api/v1/projects/{projectId}/issues/{issueId}
```

**Context Validation**:
- Returns `404` if issue exists but belongs to different project
- Ensures issues are accessed through correct project context

### Update Issue
```http
PUT /api/v1/projects/{projectId}/issues/{issueId}
Content-Type: application/json

{
  "title": "Updated title",
  "description": "Updated description",
  "estimate": 8,
  "assignee": "jane.doe@example.com"
}
```

**Update Restrictions**:
- Issue type cannot be changed
- The parent cannot be changed here; the MCP tool `issue_update_issue` can
- Use status endpoint for status changes

**Response**: `200 OK` (returns updated issue)

### Delete Issue
```http
DELETE /api/v1/projects/{projectId}/issues/{issueId}
```

**Cascade Rules**:
- Everything below the issue is deleted with it
- A deleted issue can be restored for 30 days by default, with the MCP tool `issue_restore_issue`

- An issue somebody else holds is refused with `400`. To delete it all the same, add `?force=true&reason=...`

**Response**: `204 No Content`

**Error Response**:
- `404 Not Found` - No such issue, or already deleted

### Transition Issue Status
```http
POST /api/v1/projects/{projectId}/issues/{issueId}/status
Content-Type: application/json

{
  "status": "TODO"
}
```

A task that waits for others, or that somebody else holds, is refused with `400`. To change it all the
same, add `"force": true` and a `"reason"`, which is written into the description.

**Workflow State Machine**:

```mermaid
stateDiagram-v2
    [*] --> BACKLOG
    BACKLOG --> TODO
    BACKLOG --> CANCELED
    TODO --> IN_PROGRESS
    TODO --> CANCELED
    IN_PROGRESS --> IN_REVIEW
    IN_PROGRESS --> TODO
    IN_PROGRESS --> CANCELED
    IN_REVIEW --> DONE
    IN_REVIEW --> IN_PROGRESS
    IN_REVIEW --> CANCELED
    DONE --> [*]
    CANCELED --> BACKLOG
```

**Valid Transitions**:
- `BACKLOG` → `TODO`, `CANCELED`
- `TODO` → `IN_PROGRESS`, `CANCELED`
- `IN_PROGRESS` → `IN_REVIEW`, `TODO`, `CANCELED`
- `IN_REVIEW` → `DONE`, `IN_PROGRESS`, `CANCELED`
- `DONE` → No transitions allowed
- `CANCELED` → `BACKLOG` (reopen only)

**Response**: `200 OK` (returns updated issue)

**Error Response**:
- `400 Bad Request` - No such status, or the task is blocked or held
- `422 Unprocessable Entity` - The transition is not allowed

### Get Issue Hierarchy
```http
GET /api/v1/projects/{projectId}/issues/{issueId}/hierarchy
```

Returns the issue in full, its parent and a page of its direct children, both without descriptions.

**Response**: `200 OK`
```json
{
  "issue": { /* current issue */ },
  "parent": { /* parent issue if exists */ },
  "children": [ /* direct children */ ],
  "totalDescendants": 5,
  "totalChildren": 2,
  "next": null
}
```

## Workflow Management

A workflow is a named set of statuses and the transitions between them. Issues do not use them: their
transitions are the ones above. A team server has no workflows.

```mermaid
graph LR
    A[Workflow] --> B[Initial Status]
    A --> C[Allowed Statuses]
    A --> D[Transition Rules]
    D --> E[Validation]
```

### Create Workflow

#### Using Templates
```http
POST /api/v1/workflows?template=default
```

**Available Templates**:
- `default` - All statuses, `BACKLOG` to `DONE`, with `IN_REVIEW`
- `bug` - Without `IN_REVIEW`
- `feature` - The same statuses as `default`, for work that must be reviewed

#### Custom Workflow
```http
POST /api/v1/workflows
Content-Type: application/json

{
  "name": "Custom Sprint Workflow",
  "description": "Workflow for sprint development",
  "initialStatus": "TODO",
  "allowedStatuses": ["TODO", "IN_PROGRESS", "IN_REVIEW", "DONE", "CANCELED"]
}
```

**Response**: `201 Created`
```json
{
  "id": "550e8400-e29b-41d4-a716-446655440000",
  "name": "Custom Sprint Workflow",
  "description": "Workflow for sprint development",
  "initialStatus": "TODO",
  "allowedStatuses": ["TODO", "IN_PROGRESS", "IN_REVIEW", "DONE", "CANCELED"],
  "createdAt": "2024-01-01T00:00:00Z",
  "updatedAt": "2024-01-01T00:00:00Z"
}
```

### List Workflows
```http
GET /api/v1/workflows
```

Returns all workflows in the system.

### Get Workflow
```http
GET /api/v1/workflows/{id}
```

Retrieves a specific workflow by ID.

### Update Workflow
```http
PUT /api/v1/workflows/{id}
Content-Type: application/json

{
  "name": "Updated Workflow Name",
  "description": "Updated workflow description"
}
```

**Note**: Only name and description can be updated. Status configuration is immutable.

### Delete Workflow
```http
DELETE /api/v1/workflows/{id}
```

Deletes a workflow.

**Response**: `204 No Content`, also if it is already deleted, or `404 Not Found` if there never was one

### Get Workflow Transitions
```http
GET /api/v1/workflows/{id}/transitions
```

Returns all possible status transitions for the workflow.

**Response**: `200 OK`
```json
{
  "workflowId": "550e8400-e29b-41d4-a716-446655440000",
  "transitions": [
    {
      "fromStatus": "TODO",
      "validTransitions": ["IN_PROGRESS", "CANCELED"]
    },
    {
      "fromStatus": "IN_PROGRESS",
      "validTransitions": ["IN_REVIEW", "TODO", "CANCELED"]
    }
  ]
}
```

### Validate Transition
```http
POST /api/v1/workflows/{id}/transitions/validation
Content-Type: application/json

{
  "fromStatus": "TODO",
  "toStatus": "IN_PROGRESS"
}
```

Validates whether a specific status transition is allowed. If not, `reason` says why.

**Response**: `200 OK`
```json
{
  "isValid": true
}
```

## Error Handling

The API uses standard HTTP status codes and returns structured error responses:

### Error Response Format
```json
{
  "error": "Validation failed",
  "details": "Project name must not be empty",
  "timestamp": "2024-01-01T00:00:00Z"
}
```

### Common Status Codes

| Status Code | Meaning | Common Causes |
|------------|---------|---------------|
| `200 OK` | Success | Successful GET, PUT requests |
| `201 Created` | Resource created | Successful POST requests |
| `204 No Content` | Success, no body | Successful DELETE requests |
| `400 Bad Request` | Invalid request | Validation errors, malformed IDs, business rule violations, task blocked or held |
| `401 Unauthorized` | No sign-in | Token missing or no longer valid |
| `404 Not Found` | Resource not found | Unknown IDs, wrong project context |
| `422 Unprocessable Entity` | Not in this state | Transition not allowed |
| `500 Internal Server Error` | Server error | Unexpected server issues |
| `503 Service Unavailable` | Busy or down | Other work was changing the same data (try again), database unavailable |

## Request/Response Examples

### Complete Issue Creation Flow

#### 1. Create Project
```bash
curl -X POST -H "Authorization: Bearer $TOKEN" http://127.0.0.1:47821/api/v1/projects \
  -H "Content-Type: application/json" \
  -d '{
    "name": "Mobile App Development",
    "description": "iOS and Android app for Q2 launch"
  }'
```

#### 2. Create Epic
```bash
curl -X POST -H "Authorization: Bearer $TOKEN" http://127.0.0.1:47821/api/v1/projects/{projectId}/issues \
  -H "Content-Type: application/json" \
  -d '{
    "title": "User Authentication Module",
    "description": "Complete authentication system",
    "type": "EPIC"
  }'
```

#### 3. Create Story
```bash
curl -X POST -H "Authorization: Bearer $TOKEN" http://127.0.0.1:47821/api/v1/projects/{projectId}/issues \
  -H "Content-Type: application/json" \
  -d '{
    "title": "Implement OAuth2 login",
    "description": "Support Google and GitHub OAuth",
    "type": "STORY",
    "parentId": "{epicId}",
    "estimate": 5
  }'
```

#### 4. Create Subtask
```bash
curl -X POST -H "Authorization: Bearer $TOKEN" http://127.0.0.1:47821/api/v1/projects/{projectId}/issues \
  -H "Content-Type: application/json" \
  -d '{
    "title": "Setup OAuth2 providers",
    "type": "SUBTASK",
    "parentId": "{storyId}",
    "estimate": 3
  }'
```

#### 5. Transition Status
```bash
curl -X POST -H "Authorization: Bearer $TOKEN" http://127.0.0.1:47821/api/v1/projects/{projectId}/issues/{issueId}/status \
  -H "Content-Type: application/json" \
  -d '{
    "status": "TODO"
  }'
```

The status moves one step at a time: `BACKLOG`, `TODO`, `IN_PROGRESS`.

## Migration from Legacy API

The addresses without a version are gone:

| Legacy Endpoint | New Endpoint | Changes |
|----------------|--------------|---------|
| `/api/projects` | `/api/v1/projects` | Added versioning |
| `/api/issues` | `/api/v1/projects/{projectId}/issues` | Nested under projects |
| `/api/workflows` | `/api/v1/workflows` | Added versioning |
| `/api/workflows/{id}/validate-transition` | `/api/v1/workflows/{id}/transitions/validation` | Resource-based URL |

Legacy endpoints return `404` with migration guidance.

## Text limits

| Text | Most characters |
|---|---|
| Description of an issue, project or workflow | 65,536 |
| Reason for blocking a task or forcing an action | 2,000 |
| Issue title, project name, workflow name | 255 |
| Label (50 labels a task at most), assignee | 100 |

The same limits hold for REST, the MCP tools and the dashboard. A longer text is refused with the limit and the length sent, and nothing is changed. Only what is being written is checked: a longer description stored earlier stays readable, other fields of that task can be changed, and sending the description back unchanged is accepted. A forced action adds a note below the description; the note is never refused or cut, so a description can grow past 65,536 characters this way.

## Pages

Lists of projects, issues, children and workflows take `offset` and `limit` (100 at most, and by default). `totalCount` (for children, `totalChildren`) counts everything, and `next` is the address of the following page, null on the last one.

## Limits

- A list returns 100 entries at most; see [Pages](#pages).
- There are no caching headers.

## See Also

- [API Quick Start Guide](../../guides/getting-started/api-quick-start.md) - Getting started with the API
- [API Best Practices](../../guides/development/api-best-practices.md) - Design patterns and conventions
- [API Migration Guide](../../guides/development/api-migration-guide.md) - Migrating from legacy endpoints
- [MCP Tools Reference](../mcp-tools.md) - MCP tool specifications
- [MCP Resources Reference](./mcp-resources-reference.md) - MCP resource specifications
