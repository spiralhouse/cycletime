---
title: "MCP Tools Reference"
type: reference
domain: [api, mcp, tools]
description: "Complete MCP tools specification with JSON-RPC examples and parameter details"
dependencies: [../../concepts/mcp/model-context-protocol.md]
related: [mcp-resources-reference.md, rest-api-reference.md, api-best-practices.md]
keywords: [mcp, tools, json-rpc, protocol, reference]
last_updated: 2026-12-27
---

# MCP Tools & Resources Reference

**Related Documents:**
- [MCP Concepts](../../concepts/mcp/model-context-protocol.md) - Understanding Model Context Protocol
- [MCP Resources Reference](./mcp-resources-reference.md) - Resource specifications
- [REST API Reference](./rest-api-reference.md) - REST endpoints
- [API Quick Start](../../guides/getting-started/api-quick-start.md) - Getting started
- [API Best Practices](../../guides/development/api-best-practices.md) - Development guidelines

---

## Overview

This document provides a complete reference for all implemented MCP Tools and Resources in CycleTime. For architectural concepts and integration patterns, see the [MCP Resources Specification](./mcp-resources.md).

CycleTime exposes its functionality through:
- **MCP Tools** - JSON-RPC callable functions for creating and manipulating data
- **MCP Resources** - URI-addressable data endpoints for reading project context

All tools and resources follow the Model Context Protocol (MCP) specification and are accessible through Claude Code's MCP integration.

## JSON-RPC Protocol

All MCP tools use the standard JSON-RPC 2.0 protocol.

### Request Format

```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "method": "tools/call",
  "params": {
    "name": "tool_name",
    "arguments": {
      "param1": "value1",
      "param2": "value2"
    }
  }
}
```

Call a tool by its full name, `{namespace}_{tool}`: `issue_create_issue`, `session_get_next_task`, `workflow_execute_workflow_stage`. This document uses the short names. IDs such as `issue_xyz789` are placeholders; real IDs are UUIDs.

### Response Format

```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "result": {
    "content": [
      {
        "type": "text",
        "text": "{\"id\":\"xxx\",\"name\":\"...\"}"
      }
    ]
  }
}
```

### Error Response

```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "error": {
    "code": -32600,
    "message": "Invalid Request",
    "data": "Additional error details"
  }
}
```

---

## Project Tools

Project tools manage project lifecycle and metadata.

### create_project

Create a new CycleTime project.

**Tool Name:** `create_project`

**Parameters:**

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| name | string | Yes | Project name |
| description | string | No | Project description |

**JSON-RPC Request:**

```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "method": "tools/call",
  "params": {
    "name": "create_project",
    "arguments": {
      "name": "My Project",
      "description": "A sample project for demonstration"
    }
  }
}
```

**Response:**

```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "result": {
    "content": [
      {
        "type": "text",
        "text": "{\"id\":\"proj_abc123\",\"name\":\"My Project\"}"
      }
    ]
  }
}
```

**Example Usage:**

```kotlin
// Create a new project
val response = mcpClient.callTool("create_project", buildJsonObject {
    put("name", "DevLog Application")
    put("description", "Developer logging and tracking system")
})

val project = Json.decodeFromString<JsonObject>(response.content[0].text)
println("Created project: ${project["id"]?.jsonPrimitive?.content}")
```

---

### get_project

Retrieve a project by ID.

**Tool Name:** `get_project`

**Parameters:**

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| id | string | Yes | Project ID |

**JSON-RPC Request:**

```json
{
  "jsonrpc": "2.0",
  "id": 2,
  "method": "tools/call",
  "params": {
    "name": "get_project",
    "arguments": {
      "id": "proj_abc123"
    }
  }
}
```

**Response:**

```json
{
  "jsonrpc": "2.0",
  "id": 2,
  "result": {
    "content": [
      {
        "type": "text",
        "text": "{\"id\":\"proj_abc123\",\"name\":\"My Project\",\"description\":\"A sample project\",\"createdAt\":\"2025-10-03T10:00:00Z\"}"
      }
    ]
  }
}
```

**Error Cases:**

- Project not found: Returns error with message "Project not found: {id}"

---

### list_projects

List all projects in the system.

**Tool Name:** `list_projects`

**Parameters:** None

**JSON-RPC Request:**

```json
{
  "jsonrpc": "2.0",
  "id": 3,
  "method": "tools/call",
  "params": {
    "name": "list_projects",
    "arguments": {}
  }
}
```

**Response:**

```json
{
  "jsonrpc": "2.0",
  "id": 3,
  "result": {
    "content": [
      {
        "type": "text",
        "text": "[{\"id\":\"proj_abc123\",\"name\":\"My Project\"},{\"id\":\"proj_def456\",\"name\":\"Another Project\"}]"
      }
    ]
  }
}
```

---

### update_project

Update an existing project.

**Tool Name:** `update_project`

**Parameters:**

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| id | string | Yes | Project ID |
| name | string | No | New project name |
| description | string | No | New project description |

**JSON-RPC Request:**

```json
{
  "jsonrpc": "2.0",
  "id": 4,
  "method": "tools/call",
  "params": {
    "name": "update_project",
    "arguments": {
      "id": "proj_abc123",
      "name": "Updated Project Name",
      "description": "Updated description"
    }
  }
}
```

**Response:**

```json
{
  "jsonrpc": "2.0",
  "id": 4,
  "result": {
    "content": [
      {
        "type": "text",
        "text": "{\"id\":\"proj_abc123\",\"updated\":true,\"name\":\"Updated Project Name\",\"description\":\"Updated description\"}"
      }
    ]
  }
}
```

---

## Issue Tools

Issue tools manage issues, stories, epics, and subtasks.

### create_issue

Create a new issue with proper hierarchy support.

**Tool Name:** `create_issue`

**Parameters:**

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| title | string | Yes | Issue title |
| description | string | No | Issue description |
| projectId | string | Yes | Project ID this issue belongs to |
| type | string | No | Issue type: "EPIC", "STORY", "SUBTASK" (default: "STORY") |
| parentId | string | No | Parent issue ID for hierarchical relationships (see Hierarchy Rules below) |
| estimate | integer | No | Points: 1, 2, 3, 5, 8 or 13. Not allowed for EPIC |
| status | string | No | "BACKLOG" or "TODO" (default: "BACKLOG") |
| dependencies | string[] | No | IDs of existing issues that must be DONE before this one is ready |

The call is all or nothing: if any value is invalid, no issue is created.

**Hierarchy Rules:**

CycleTime enforces strict hierarchy validation:

- **EPIC**: Cannot have parent (top-level only)
- **STORY**: Can have EPIC parent or no parent
- **SUBTASK**: Must have STORY parent

**Valid Hierarchies:**
- ✅ Epic with no parent (top-level)
- ✅ Story with Epic parent
- ✅ Story with no parent (orphan story)
- ✅ Subtask with Story parent

**Invalid Hierarchies:**
- ❌ Epic with any parent
- ❌ Story with Subtask parent
- ❌ Subtask with Epic parent
- ❌ Subtask with no parent

**JSON-RPC Request Example (Simple Story):**

```json
{
  "jsonrpc": "2.0",
  "id": 5,
  "method": "tools/call",
  "params": {
    "name": "create_issue",
    "arguments": {
      "title": "Implement user authentication",
      "description": "Add login/logout functionality with JWT",
      "projectId": "proj_abc123",
      "type": "STORY",
      "estimate": 5,
      "status": "TODO",
      "dependencies": ["issue_abc123"]
    }
  }
}
```

**Response:**

```json
{
  "jsonrpc": "2.0",
  "id": 5,
  "result": {
    "content": [
      {
        "type": "text",
        "text": "{\"id\":\"issue_xyz789\",\"title\":\"Implement user authentication\"}"
      }
    ]
  }
}
```

#### Hierarchical Issue Creation

**Complete Epic → Story → Subtask Example:**

```kotlin
// 1. Create Epic (no parent)
val epicResponse = mcpClient.callTool("create_issue", buildJsonObject {
    put("title", "User Management System")
    put("description", "Complete user management functionality")
    put("projectId", "proj_abc123")
    put("type", "EPIC")
    // No parentId - Epics cannot have parents
})

val epic = Json.decodeFromString<JsonObject>(epicResponse.content[0].text)
val epicId = epic["id"]?.jsonPrimitive?.content ?: error("No epic ID")

// 2. Create Story under Epic
val storyResponse = mcpClient.callTool("create_issue", buildJsonObject {
    put("title", "User Login")
    put("description", "Implement login functionality")
    put("projectId", "proj_abc123")
    put("type", "STORY")
    put("parentId", epicId)  // ✅ Story with Epic parent
})

val story = Json.decodeFromString<JsonObject>(storyResponse.content[0].text)
val storyId = story["id"]?.jsonPrimitive?.content ?: error("No story ID")

// 3. Create Subtask under Story
val subtaskResponse = mcpClient.callTool("create_issue", buildJsonObject {
    put("title", "Create login form UI")
    put("description", "React component for login form")
    put("projectId", "proj_abc123")
    put("type", "SUBTASK")
    put("parentId", storyId)  // ✅ Subtask with Story parent
})
```

**JSON-RPC Examples:**

**Creating an Epic (no parent):**

```json
{
  "jsonrpc": "2.0",
  "method": "tools/call",
  "params": {
    "name": "create_issue",
    "arguments": {
      "title": "Phase 1: Authentication",
      "description": "Complete authentication system",
      "projectId": "proj_abc123",
      "type": "EPIC"
    }
  }
}
```

**Creating a Story with Epic parent:**

```json
{
  "jsonrpc": "2.0",
  "method": "tools/call",
  "params": {
    "name": "create_issue",
    "arguments": {
      "title": "User Login",
      "description": "Login functionality with JWT",
      "projectId": "proj_abc123",
      "type": "STORY",
      "parentId": "epic_abc123"
    }
  }
}
```

**Creating a Subtask with Story parent:**

```json
{
  "jsonrpc": "2.0",
  "method": "tools/call",
  "params": {
    "name": "create_issue",
    "arguments": {
      "title": "Login form component",
      "description": "React login form UI",
      "projectId": "proj_abc123",
      "type": "SUBTASK",
      "parentId": "story_xyz789"
    }
  }
}
```

#### Project ID

`projectId` is required for every issue, including children. It is not taken from the parent.

#### Validation Errors

| Message | Cause |
|---------|-------|
| "{param} is required" | `title` or `projectId` is missing |
| "Project with ID {id} not found" | Unknown project |
| "Issue with ID {id} not found" | Unknown parent or dependency |
| "A new issue must be BACKLOG or TODO, not {status}" | Any other starting status |
| "Invalid IssueStatus: {value}" | Not a status |
| "estimate must be an integer" | Estimate is not a whole number |
| "Estimate must be a valid Fibonacci number: 1, 2, 3, 5, 8, 13" | Any other estimate |
| "Epics cannot have estimates" | `estimate` set on an EPIC |
| "dependencies must be an array of strings" | Wrong type |
| "Dependency already exists" | The same ID is listed twice |

A missing parameter returns code -32602 with the prefix "Invalid params: ". Other failures return code -32000 with the prefix "Tool handler error: ". This holds for all tools.

**Invalid: Epic with parent**

```json
{
  "name": "create_issue",
  "arguments": {
    "type": "EPIC",
    "parentId": "some_parent_id",
    "title": "Invalid Epic",
    "projectId": "proj_abc123"
  }
}
```

**Error Response:**

```json
{
  "jsonrpc": "2.0",
  "error": {
    "code": -32000,
    "message": "Tool handler error: Issue hierarchy violation: EPIC cannot have parent of type EPIC"
  }
}
```

**Invalid: Subtask with Epic parent**

```json
{
  "name": "create_issue",
  "arguments": {
    "type": "SUBTASK",
    "parentId": "epic_abc123",
    "title": "Invalid Subtask",
    "projectId": "proj_abc123"
  }
}
```

**Error Response:**

```json
{
  "jsonrpc": "2.0",
  "error": {
    "code": -32000,
    "message": "Tool handler error: Issue hierarchy violation: SUBTASK cannot have parent of type EPIC"
  }
}
```

**Invalid: Subtask with no parent**

```json
{
  "name": "create_issue",
  "arguments": {
    "type": "SUBTASK",
    "title": "Orphan Subtask",
    "projectId": "proj_abc123"
    // Missing required parentId for SUBTASK
  }
}
```

**Error Response:**

```json
{
  "jsonrpc": "2.0",
  "error": {
    "code": -32000,
    "message": "Tool handler error: Issue hierarchy violation: SUBTASK cannot have parent of type none"
  }
}
```

**Invalid: Story with Subtask parent**

```json
{
  "name": "create_issue",
  "arguments": {
    "type": "STORY",
    "parentId": "subtask_xyz789",
    "title": "Invalid Story",
    "projectId": "proj_abc123"
  }
}
```

**Error Response:**

```json
{
  "jsonrpc": "2.0",
  "error": {
    "code": -32000,
    "message": "Tool handler error: Issue hierarchy violation: STORY cannot have parent of type SUBTASK"
  }
}
```

**Invalid: Non-existent parent ID**

```json
{
  "name": "create_issue",
  "arguments": {
    "type": "SUBTASK",
    "parentId": "non_existent_id",
    "title": "Subtask",
    "projectId": "proj_abc123"
  }
}
```

**Error Response:**

```json
{
  "jsonrpc": "2.0",
  "error": {
    "code": -32000,
    "message": "Tool handler error: Issue with ID non_existent_id not found"
  }
}
```

---

### get_issue

Retrieve an issue by ID.

**Tool Name:** `get_issue`

**Parameters:**

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| id | string | Yes | Issue ID |

**JSON-RPC Request:**

```json
{
  "jsonrpc": "2.0",
  "id": 6,
  "method": "tools/call",
  "params": {
    "name": "get_issue",
    "arguments": {
      "id": "issue_xyz789"
    }
  }
}
```

**Response:**

```json
{
  "jsonrpc": "2.0",
  "id": 6,
  "result": {
    "content": [
      {
        "type": "text",
        "text": "{\"id\":\"issue_xyz789\",\"title\":\"Implement user authentication\",\"description\":\"Add login/logout functionality\",\"type\":\"STORY\",\"status\":\"TODO\"}"
      }
    ]
  }
}
```

**Error Cases:**

- Issue not found: Returns error with message "Issue not found: {id}"

---

### list_issues

List issues. Filters can be combined.

**Tool Name:** `list_issues`

**Parameters:**

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| projectId | string | No | Only issues of this project |
| status | string | No | Only issues with this status: "BACKLOG", "TODO", "IN_PROGRESS", "IN_REVIEW", "DONE", "CANCELED" |
| includeDeleted | boolean | No | Include soft-deleted issues (default: false) |

**JSON-RPC Request:**

```json
{
  "jsonrpc": "2.0",
  "id": 7,
  "method": "tools/call",
  "params": {
    "name": "list_issues",
    "arguments": {
      "projectId": "proj_abc123",
      "status": "TODO"
    }
  }
}
```

**Response:** the `text` field holds this JSON. Each issue has the same fields as in the [update_issue](#update_issue) response.

```json
{
  "issues": [
    {"id": "issue_xyz789", "title": "Implement user authentication", "type": "STORY", "status": "TODO"}
  ],
  "totalCount": 1
}
```

(Issue fields shortened.)

**Error Cases:**

- Unknown status: "Invalid IssueStatus: {value}"
- Unknown project: not an error; the list is empty

---

### update_issue

Update an existing issue. All changes apply in one transaction: if one fails, nothing changes.

**Tool Name:** `update_issue`

**Parameters:**

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| id | string | Yes | Issue ID |
| title | string | No | New issue title |
| description | string | No | New issue description |
| status | string | No | New status; must be an allowed move (see below) |
| assigneeId | string | No | New assignee |
| addDependencies | string[] | No | IDs of issues to start depending on |
| removeDependencies | string[] | No | IDs of issues to stop depending on; applied before `addDependencies` |

The issue type cannot be changed.

#### Status Order

The normal order is TODO → IN_PROGRESS → IN_REVIEW → DONE. Steps cannot be skipped: IN_PROGRESS cannot go straight to DONE.

| From | Allowed next |
|------|--------------|
| BACKLOG | TODO, CANCELED |
| TODO | IN_PROGRESS, CANCELED |
| IN_PROGRESS | IN_REVIEW, TODO, CANCELED |
| IN_REVIEW | DONE, IN_PROGRESS, CANCELED |
| DONE | none |
| CANCELED | BACKLOG |

Setting the status an issue already has is an error.

**JSON-RPC Request:**

```json
{
  "jsonrpc": "2.0",
  "id": 8,
  "method": "tools/call",
  "params": {
    "name": "update_issue",
    "arguments": {
      "id": "issue_xyz789",
      "status": "IN_PROGRESS",
      "assigneeId": "worker-1",
      "addDependencies": ["issue_def456"],
      "removeDependencies": ["issue_abc123"]
    }
  }
}
```

**Response:** the `text` field holds the full updated issue.

```json
{
  "id": "issue_xyz789",
  "title": "Implement user authentication",
  "description": "Add login/logout functionality with JWT",
  "type": "STORY",
  "status": "IN_PROGRESS",
  "parentId": null,
  "projectId": "proj_abc123",
  "estimate": {"value": 5},
  "assigneeId": "worker-1",
  "dependencies": ["issue_def456"],
  "blockedBy": [],
  "createdAt": "2026-12-27T09:00:00Z",
  "updatedAt": "2026-12-27T10:00:00Z"
}
```

**Error Cases:**

| Message | Cause |
|---------|-------|
| "Issue with ID {id} not found" | Unknown issue or dependency to add |
| "Cannot transition from {from} to {to}" | Move not allowed |
| "Invalid IssueStatus: {value}" | Not a status |
| "Adding dependency from {id} to {id} would create a circular dependency" | Cycle |
| "Issue cannot depend on itself" | Own ID in `addDependencies` |
| "Dependency already exists" | Issue already depends on that ID |

Removing a dependency the issue does not have is not an error.

---

## Session Tools

Session tools manage work sessions and task context.

### create_session

Create a new work session for a project.

**Tool Name:** `create_session`

**Parameters:**

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| projectId | string | Yes | Project ID for the session |

**JSON-RPC Request:**

```json
{
  "jsonrpc": "2.0",
  "id": 9,
  "method": "tools/call",
  "params": {
    "name": "create_session",
    "arguments": {
      "projectId": "proj_abc123"
    }
  }
}
```

**Response:**

```json
{
  "jsonrpc": "2.0",
  "id": 9,
  "result": {
    "content": [
      {
        "type": "text",
        "text": "Session created for project proj_abc123 (Key: session_xyz789)"
      }
    ]
  }
}
```

---

### list_active_sessions

List all currently active sessions.

**Tool Name:** `list_active_sessions`

**Parameters:** None

**JSON-RPC Request:**

```json
{
  "jsonrpc": "2.0",
  "id": 10,
  "method": "tools/call",
  "params": {
    "name": "list_active_sessions",
    "arguments": {}
  }
}
```

**Response:**

```json
{
  "jsonrpc": "2.0",
  "id": 10,
  "result": {
    "content": [
      {
        "type": "text",
        "text": "{\"sessions\":[{\"sessionKey\":\"session_xyz789\",\"projectId\":\"proj_abc123\",\"createdAt\":\"2025-10-03T10:00:00Z\",\"lastActivity\":\"2025-10-03T10:15:00Z\"}]}"
      }
    ]
  }
}
```

---

### get_session

Get session details by session key.

**Tool Name:** `get_session`

**Parameters:**

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| sessionKey | string | Yes | Session key |

**JSON-RPC Request:**

```json
{
  "jsonrpc": "2.0",
  "id": 11,
  "method": "tools/call",
  "params": {
    "name": "get_session",
    "arguments": {
      "sessionKey": "session_xyz789"
    }
  }
}
```

**Response:**

```json
{
  "jsonrpc": "2.0",
  "id": 11,
  "result": {
    "content": [
      {
        "type": "text",
        "text": "{\"sessionKey\":\"session_xyz789\",\"projectId\":\"proj_abc123\",\"createdAt\":\"2025-10-03T10:00:00Z\",\"lastActivity\":\"2025-10-03T10:15:00Z\",\"status\":\"active\"}"
      }
    ]
  }
}
```

**Error Cases:**

- Session not found: Returns error with message "Session not found: {sessionKey}"

---

### get_active_session

Get the currently active session.

**Tool Name:** `get_active_session`

**Parameters:** None

**JSON-RPC Request:**

```json
{
  "jsonrpc": "2.0",
  "id": 12,
  "method": "tools/call",
  "params": {
    "name": "get_active_session",
    "arguments": {}
  }
}
```

**Response (Active Session Found):**

```json
{
  "jsonrpc": "2.0",
  "id": 12,
  "result": {
    "content": [
      {
        "type": "text",
        "text": "{\"sessionKey\":\"session_xyz789\",\"projectId\":\"proj_abc123\",\"status\":\"active\"}"
      }
    ]
  }
}
```

**Response (No Active Session):**

```json
{
  "jsonrpc": "2.0",
  "id": 12,
  "result": {
    "content": [
      {
        "type": "text",
        "text": "{\"id\":\"no-active-session\",\"message\":\"No active session found\"}"
      }
    ]
  }
}
```

---

### list_sessions

List all sessions (active and inactive).

**Tool Name:** `list_sessions`

**Parameters:** None

**JSON-RPC Request:**

```json
{
  "jsonrpc": "2.0",
  "id": 13,
  "method": "tools/call",
  "params": {
    "name": "list_sessions",
    "arguments": {}
  }
}
```

**Response:**

```json
{
  "jsonrpc": "2.0",
  "id": 13,
  "result": {
    "content": [
      {
        "type": "text",
        "text": "{\"sessions\":[{\"sessionKey\":\"session_xyz789\",\"projectId\":\"proj_abc123\",\"status\":\"active\"},{\"sessionKey\":\"session_old123\",\"projectId\":\"proj_abc123\",\"status\":\"inactive\"}]}"
      }
    ]
  }
}
```

---

### get_next_task

Get the next ready task of a project, and optionally claim it.

**Tool Name:** `get_next_task`

**Parameters:**

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| projectId | string | Yes | Project ID |
| assigneeId | string | No | Who claims the task; used only with `claim` |
| claim | boolean | No | Claim the task (default: false) |

**Which task is returned:**

- A task is ready when it has no children, is BACKLOG or TODO, and every dependency is DONE.
- The task with the most direct and indirect dependents comes first, then the oldest.
- A canceled dependency is not DONE, so it keeps blocking until you remove it with `update_issue` and `removeDependencies`.

**Claiming:** with `claim: true` the task moves to IN_PROGRESS and is assigned to `assigneeId`. Claiming is atomic: two callers never get the same task. This holds for one server process per database; do not run several servers on the same database. Without `claim` nothing changes, and another caller can get the same task.

**JSON-RPC Request:**

```json
{
  "jsonrpc": "2.0",
  "id": 14,
  "method": "tools/call",
  "params": {
    "name": "get_next_task",
    "arguments": {
      "projectId": "proj_abc123",
      "assigneeId": "worker-1",
      "claim": true
    }
  }
}
```

**Response:** the `text` field holds this JSON (issue fields shortened).

```json
{
  "task": {"id": "issue_xyz789", "title": "Create login endpoint", "status": "IN_PROGRESS", "assigneeId": "worker-1"},
  "remaining": 4,
  "inProgress": 1,
  "blocked": 2
}
```

| Field | Description |
|-------|-------------|
| task | The issue, or `null` when none is ready |
| remaining | Issues that are not DONE or CANCELED |
| inProgress | Issues that are IN_PROGRESS or IN_REVIEW |
| blocked | BACKLOG or TODO issues with a dependency that is not DONE |

The counts cover only issues without children, and include the effect of the claim. When `task` is `null` but `remaining` is above 0, work is still in progress or blocked.

**Error Cases:**

- Missing project: "projectId is required"
- Unknown project: "Project with ID {id} not found"

---

## Workflow Tools

Workflow tools manage development workflows and stages.

### create_workflow

Create a new workflow. Every workflow created here allows the statuses TODO, IN_PROGRESS, IN_REVIEW and DONE.

**Tool Name:** `create_workflow`

**Parameters:**

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| name | string | Yes | Workflow name |
| description | string | No | Workflow description |
| stages | array | No | Array of stage objects with name and description. Only counted in `stageCount`; not stored, and not usable in `execute_workflow_stage` |

**JSON-RPC Request:**

```json
{
  "jsonrpc": "2.0",
  "id": 15,
  "method": "tools/call",
  "params": {
    "name": "create_workflow",
    "arguments": {
      "name": "TDD Workflow",
      "description": "Test-driven development workflow",
      "stages": [
        {"name": "red", "description": "Write failing test"},
        {"name": "green", "description": "Make test pass"},
        {"name": "refactor", "description": "Improve code quality"}
      ]
    }
  }
}
```

**Response:**

```json
{
  "jsonrpc": "2.0",
  "id": 15,
  "result": {
    "content": [
      {
        "type": "text",
        "text": "{\"id\":\"workflow-abc123\",\"name\":\"TDD Workflow\",\"description\":\"Test-driven development workflow\",\"created\":true,\"stageCount\":3}"
      }
    ]
  }
}
```

---

### list_workflows

List all available workflows.

**Tool Name:** `list_workflows`

**Parameters:** None

**JSON-RPC Request:**

```json
{
  "jsonrpc": "2.0",
  "id": 16,
  "method": "tools/call",
  "params": {
    "name": "list_workflows",
    "arguments": {}
  }
}
```

**Response:**

```json
{
  "jsonrpc": "2.0",
  "id": 16,
  "result": {
    "content": [
      {
        "type": "text",
        "text": "[{\"id\":\"workflow-1\",\"name\":\"Standard Development Workflow\",\"description\":\"Default workflow for development tasks\",\"stages\":[\"analysis\",\"implementation\",\"testing\",\"review\"]}]"
      }
    ]
  }
}
```

**Note:** Current implementation (SPI-663) returns unwrapped JSON array. This will be fixed to match the wrapped format shown above.

---

### execute_workflow_stage

Move an issue to a workflow stage. A stage is an issue status. The move must be allowed by both the workflow and the [status order](#status-order).

**Tool Name:** `execute_workflow_stage`

**Parameters:**

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| workflowId | string | Yes | Workflow ID |
| stage | string | Yes | Status to move the issue to, e.g. "IN_PROGRESS" |
| issueId | string | Yes | Issue ID |

**JSON-RPC Request:**

```json
{
  "jsonrpc": "2.0",
  "id": 17,
  "method": "tools/call",
  "params": {
    "name": "execute_workflow_stage",
    "arguments": {
      "workflowId": "workflow-abc123",
      "stage": "IN_PROGRESS",
      "issueId": "issue_xyz789"
    }
  }
}
```

**Response:** the `text` field holds the issue's new status and the stages it can move to next.

```json
{
  "workflowId": "workflow-abc123",
  "issueId": "issue_xyz789",
  "status": "IN_PROGRESS",
  "nextStages": ["IN_REVIEW", "TODO"]
}
```

**Error Cases** (the issue is not changed):

| Message | Cause |
|---------|-------|
| "{param} is required" | Missing parameter |
| "Invalid IssueStatus: {value}" | `stage` is not a status |
| "Workflow not found: {id}" | Unknown workflow |
| "Issue with ID {id} not found" | Unknown issue |
| "Invalid transition from {from} to {to} in workflow '{name}'" | Move not allowed |

An issue in BACKLOG or CANCELED is outside workflows made with `create_workflow`. Move it to TODO with `update_issue` first (CANCELED goes through BACKLOG).

---

## MCP Resources

Resources are URI-addressable data endpoints accessible through the `resources/read` MCP method.

### Resource URI Patterns

CycleTime provides the following resource patterns:

| Resource URI | Description | Content Type |
|--------------|-------------|--------------|
| `cycletime://projects` | List all projects | application/json |
| `cycletime://projects/{id}` | Get specific project | application/json |
| `cycletime://issues` | List all issues | application/json |
| `cycletime://issues/{id}` | Get specific issue | application/json |
| `cycletime://sessions` | List all sessions | application/json |
| `cycletime://sessions/{id}` | Get specific session | application/json |
| `cycletime://sessions/active` | List active sessions | application/json |
| `cycletime://workflows` | List all workflows | application/json |
| `cycletime://workflows/{id}` | Get specific workflow | application/json |
| `cycletime://tasks/next` | Get next available task | application/json |

### Reading Resources

Resources are read using the standard MCP `resources/read` method.

**Request Format:**

```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "method": "resources/read",
  "params": {
    "uri": "cycletime://projects"
  }
}
```

**Response Format:**

```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "result": {
    "contents": [
      {
        "uri": "cycletime://projects",
        "mimeType": "application/json",
        "text": "[{\"id\":\"proj_abc123\",\"name\":\"My Project\"}]"
      }
    ]
  }
}
```

### Project Resources

#### List All Projects

**URI:** `cycletime://projects`

**Example Request:**

```json
{
  "jsonrpc": "2.0",
  "method": "resources/read",
  "params": {
    "uri": "cycletime://projects"
  }
}
```

**Response Data:**

```json
[
  {
    "id": "proj_abc123",
    "name": "DevLog Application",
    "description": "Developer logging system",
    "createdAt": "2025-10-03T10:00:00Z"
  },
  {
    "id": "proj_def456",
    "name": "API Gateway",
    "description": "Microservices gateway",
    "createdAt": "2025-10-01T08:00:00Z"
  }
]
```

#### Get Specific Project

**URI:** `cycletime://projects/{projectId}`

**Example Request:**

```json
{
  "jsonrpc": "2.0",
  "method": "resources/read",
  "params": {
    "uri": "cycletime://projects/proj_abc123"
  }
}
```

**Response Data:**

```json
{
  "id": "proj_abc123",
  "name": "DevLog Application",
  "description": "Developer logging and tracking system",
  "createdAt": "2025-10-03T10:00:00Z",
  "updatedAt": "2025-10-03T15:30:00Z",
  "status": "active"
}
```

**Error Cases:**

- Invalid project ID: Returns error "Project not found: {projectId}"
- Malformed URI (contains multiple path segments): Returns null resource

### Issue Resources

#### List All Issues

**URI:** `cycletime://issues`

**Example Request:**

```json
{
  "jsonrpc": "2.0",
  "method": "resources/read",
  "params": {
    "uri": "cycletime://issues"
  }
}
```

**Response Data:**

```json
[
  {
    "id": "issue_xyz789",
    "title": "Implement user authentication",
    "type": "STORY",
    "status": "IN_PROGRESS",
    "projectId": "proj_abc123"
  },
  {
    "id": "issue_abc456",
    "title": "Add user profile page",
    "type": "STORY",
    "status": "TODO",
    "projectId": "proj_abc123"
  }
]
```

#### Get Specific Issue

**URI:** `cycletime://issues/{issueId}`

**Example Request:**

```json
{
  "jsonrpc": "2.0",
  "method": "resources/read",
  "params": {
    "uri": "cycletime://issues/issue_xyz789"
  }
}
```

**Response Data:**

```json
{
  "id": "issue_xyz789",
  "title": "Implement user authentication",
  "description": "Add JWT-based login/logout functionality",
  "type": "STORY",
  "status": "IN_PROGRESS",
  "projectId": "proj_abc123",
  "createdAt": "2025-10-03T10:00:00Z",
  "updatedAt": "2025-10-03T11:00:00Z"
}
```

**Error Cases:**

- Invalid issue ID: Returns error "Issue not found: {issueId}"

### Session Resources

#### List All Sessions

**URI:** `cycletime://sessions`

**Example Request:**

```json
{
  "jsonrpc": "2.0",
  "method": "resources/read",
  "params": {
    "uri": "cycletime://sessions"
  }
}
```

**Response Data:**

```json
{
  "sessions": [
    {
      "sessionKey": "session_xyz789",
      "projectId": "proj_abc123",
      "createdAt": "2025-10-03T10:00:00Z",
      "lastActivity": "2025-10-03T15:30:00Z",
      "status": "active"
    }
  ]
}
```

#### Get Active Sessions

**URI:** `cycletime://sessions/active`

**Example Request:**

```json
{
  "jsonrpc": "2.0",
  "method": "resources/read",
  "params": {
    "uri": "cycletime://sessions/active"
  }
}
```

**Response Data:**

```json
{
  "sessions": [
    {
      "sessionKey": "session_xyz789",
      "projectId": "proj_abc123",
      "status": "active",
      "lastActivity": "2025-10-03T15:30:00Z"
    }
  ]
}
```

#### Get Specific Session

**URI:** `cycletime://sessions/{sessionKey}`

**Example Request:**

```json
{
  "jsonrpc": "2.0",
  "method": "resources/read",
  "params": {
    "uri": "cycletime://sessions/session_xyz789"
  }
}
```

**Response Data:**

```json
{
  "sessionKey": "session_xyz789",
  "projectId": "proj_abc123",
  "createdAt": "2025-10-03T10:00:00Z",
  "lastActivity": "2025-10-03T15:30:00Z",
  "status": "active",
  "currentTask": "issue_xyz789"
}
```

**Error Cases:**

- Invalid session key: Returns error "Session not found: {sessionKey}"

### Workflow Resources

#### List All Workflows

**URI:** `cycletime://workflows`

**Example Request:**

```json
{
  "jsonrpc": "2.0",
  "method": "resources/read",
  "params": {
    "uri": "cycletime://workflows"
  }
}
```

**Response Data:**

```json
[]
```

Note: Currently returns empty array as workflows are under development.

#### Get Specific Workflow

**URI:** `cycletime://workflows/{workflowId}`

**Example Request:**

```json
{
  "jsonrpc": "2.0",
  "method": "resources/read",
  "params": {
    "uri": "cycletime://workflows/workflow-1"
  }
}
```

**Response Data:**

```json
{
  "id": "workflow-1",
  "name": "Workflow workflow-1",
  "status": "active"
}
```

#### Get Next Task

**URI:** `cycletime://tasks/next`

**Example Request:**

```json
{
  "jsonrpc": "2.0",
  "method": "resources/read",
  "params": {
    "uri": "cycletime://tasks/next"
  }
}
```

**Response Data:**

```json
{
  "message": "No tasks available"
}
```

Note: Currently returns placeholder message. Will provide actual task recommendations when workflow engine is implemented.

---

## Common Usage Patterns

### Pattern 1: Project Initialization

```kotlin
// 1. Create a new project
val createResponse = mcpClient.callTool("create_project", buildJsonObject {
    put("name", "New Application")
    put("description", "My new application project")
})

val project = Json.decodeFromString<JsonObject>(createResponse.content[0].text)
val projectId = project["id"]?.jsonPrimitive?.content ?: error("No project ID")

// 2. Create initial issues
mcpClient.callTool("create_issue", buildJsonObject {
    put("title", "Setup project structure")
    put("description", "Initialize project files and dependencies")
    put("projectId", projectId)
    put("type", "STORY")
})

// 3. Create a work session
mcpClient.callTool("create_session", buildJsonObject {
    put("projectId", projectId)
})

// 4. Read project context
val projectData = mcpClient.readResource("cycletime://projects/$projectId")
```

### Pattern 2: Issue Management Workflow with Hierarchy

```kotlin
// 1. List all issues
val issuesResponse = mcpClient.readResource("cycletime://issues")
val issues = Json.decodeFromString<JsonArray>(issuesResponse.contents[0].text)

// 2. Create an Epic
val epicResponse = mcpClient.callTool("create_issue", buildJsonObject {
    put("title", "Authentication System")
    put("description", "Complete authentication implementation")
    put("projectId", "proj_abc123")
    put("type", "EPIC")
})

val epic = Json.decodeFromString<JsonObject>(epicResponse.content[0].text)
val epicId = epic["id"]?.jsonPrimitive?.content ?: error("No epic ID")

// 3. Create a Story under Epic
val storyResponse = mcpClient.callTool("create_issue", buildJsonObject {
    put("title", "User authentication")
    put("description", "Implement JWT authentication")
    put("projectId", "proj_abc123")
    put("type", "STORY")
    put("parentId", epicId)  // Link to Epic
})

val story = Json.decodeFromString<JsonObject>(storyResponse.content[0].text)
val storyId = story["id"]?.jsonPrimitive?.content ?: error("No story ID")

// 4. Create Subtasks under Story
mcpClient.callTool("create_issue", buildJsonObject {
    put("title", "Create login endpoint")
    put("description", "POST /api/auth/login")
    put("projectId", "proj_abc123")
    put("type", "SUBTASK")
    put("parentId", storyId)  // Link to Story
})

mcpClient.callTool("create_issue", buildJsonObject {
    put("title", "Create logout endpoint")
    put("description", "POST /api/auth/logout")
    put("projectId", "proj_abc123")
    put("type", "SUBTASK")
    put("parentId", storyId)  // Link to Story
})

// 5. Update issue details
mcpClient.callTool("update_issue", buildJsonObject {
    put("id", storyId)
    put("description", "Implement JWT authentication with refresh tokens")
})
```

### Pattern 3: Session-Based Development

```kotlin
// 1. Create or get active session
var sessionResponse = mcpClient.callTool("get_active_session", buildJsonObject {})
var sessionData = Json.decodeFromString<JsonObject>(sessionResponse.content[0].text)

if (sessionData["id"]?.jsonPrimitive?.content == "no-active-session") {
    // Create new session
    sessionResponse = mcpClient.callTool("create_session", buildJsonObject {
        put("projectId", "proj_abc123")
    })
}

// 2. Claim the next task
val nextTaskResponse = mcpClient.callTool("get_next_task", buildJsonObject {
    put("projectId", "proj_abc123")
    put("assigneeId", "worker-1")
    put("claim", true)
})

val next = Json.decodeFromString<JsonObject>(nextTaskResponse.content[0].text)
val task = next["task"] as? JsonObject // null when no task is ready

if (task != null) {
    println("Working on: ${task["title"]?.jsonPrimitive?.content}")

    // 3. Work on task...

    // 4. Update task status, one step at a time
    for (status in listOf("IN_REVIEW", "DONE")) {
        mcpClient.callTool("update_issue", buildJsonObject {
            put("id", task["id"]?.jsonPrimitive?.content)
            put("status", status)
        })
    }
}

// 5. List all sessions for review
val sessionsData = mcpClient.readResource("cycletime://sessions")
```

### Pattern 4: Cross-Session Context Recovery

```kotlin
// In a new Claude Code session, recover project context

// 1. List all projects
val projectsData = mcpClient.readResource("cycletime://projects")
val projects = Json.decodeFromString<JsonArray>(projectsData.contents[0].text)

// 2. Get active sessions
val activeSessionsData = mcpClient.readResource("cycletime://sessions/active")
val activeSessions = Json.decodeFromString<JsonObject>(activeSessionsData.contents[0].text)

// 3. Read specific project details
if (projects.size > 0) {
    val projectId = projects[0].jsonObject["id"]?.jsonPrimitive?.content
    val projectData = mcpClient.readResource("cycletime://projects/$projectId")

    // 4. List issues for context
    val issuesData = mcpClient.readResource("cycletime://issues")

    // Context is now fully recovered - continue work
}
```

---

## Best Practices

### Tool Usage

1. **Always validate IDs** before calling tools that require resource IDs
2. **Use appropriate issue types** - EPIC for high-level features, STORY for user-facing functionality, SUBTASK for implementation details
3. **Respect hierarchy rules** - Epics cannot have parents, Stories can have Epic parents, Subtasks must have Story parents
4. **Validate parent existence** - Ensure parent issue exists before creating child issues
5. **Create sessions per project** - Maintain separate sessions for different projects
6. **Handle errors gracefully** - Check for error responses and handle "not found" cases

### Issue Hierarchy Best Practices

1. **Top-down creation** - Create Epics first, then Stories, then Subtasks
2. **Explicit project IDs** - Always specify `projectId`; it is required
3. **Validate before creation** - Check parent type before creating child issues
4. **Error handling** - Handle `HierarchyViolationException` for invalid parent relationships
5. **Use appropriate granularity** -
   - Epics: Major features or project phases (weeks/months of work)
   - Stories: User-facing functionality (days/week of work)
   - Subtasks: Implementation tasks (hours/days of work)

### Resource Reading

1. **Cache resource data** when appropriate to minimize reads
2. **Use specific resources** (`cycletime://projects/{id}`) instead of listing all resources when you know the ID
3. **Read active sessions** (`cycletime://sessions/active`) instead of all sessions for current context
4. **Parse JSON responses** properly with error handling

### Performance

1. **Batch operations** when creating multiple issues - minimize round trips
2. **Use resource URIs** for read-heavy operations instead of repeated tool calls
3. **Leverage session context** to avoid repeated project lookups
4. **Filter data client-side** when listing large collections

---

## Error Handling

### Common Errors

| Error Message | Cause | Solution |
|---------------|-------|----------|
| "Project not found: {id}" | Invalid project ID | Verify project exists with `list_projects` |
| "Issue not found: {id}" | Invalid issue ID | Verify issue exists with `list_issues` |
| "Session not found: {sessionKey}" | Invalid session key | Create new session or list active sessions |
| "Resource not found: {uri}" | Invalid resource URI | Check URI pattern against documentation |
| "{param} is required" | Missing required parameter | Add required parameter to request |

### Edge Case Errors

| Error Message | Cause | Solution |
|---------------|-------|----------|
| "Project not found: {projectId}" when calling create_issue | Invalid or non-existent projectId parameter | Verify project exists using `get_project` or `list_projects` before creating issue |
| "Invalid issue type: {type}" | Malformed type enum value (not EPIC, STORY, or SUBTASK) | Use valid enum value: "EPIC", "STORY", or "SUBTASK" (case-sensitive) |
| Returns null resource | Resource URI contains multiple path segments (e.g., `cycletime://projects/foo/bar`) | Use single-segment URIs: `cycletime://projects/{id}` not `cycletime://projects/{id}/extra` |
| "Invalid resource URI format" | Malformed URI pattern | Follow documented patterns: `cycletime://` prefix with valid resource type |

### Hierarchy Validation Errors

| Error Message | Cause | Solution |
|---------------|-------|----------|
| "Issue hierarchy violation: EPIC cannot have parent of type EPIC" | Attempting to create Epic with parentId | Remove `parentId` parameter - Epics cannot have parents |
| "Issue hierarchy violation: EPIC cannot have parent of type STORY" | Attempting to create Epic with Story parent | Remove `parentId` parameter - Epics are always top-level |
| "Issue hierarchy violation: SUBTASK cannot have parent of type EPIC" | Attempting to create Subtask with Epic parent | Create Story first, then create Subtask with Story parentId |
| "Issue hierarchy violation: SUBTASK cannot have parent of type none" | Creating Subtask without parentId | Add `parentId` with valid Story ID - Subtasks require Story parent |
| "Issue hierarchy violation: STORY cannot have parent of type SUBTASK" | Attempting to create Story with Subtask parent | Use Epic parentId or omit parentId for orphan Story |
| "Issue with ID {parentId} not found" | parentId references non-existent issue | Verify parent issue exists using `get_issue` before creating child |

### Error Response Handling

```kotlin
try {
    val response = mcpClient.callTool("get_project", buildJsonObject {
        put("id", "invalid_id")
    })

    if (response.error != null) {
        println("Error: ${response.error.message}")
        // Handle error appropriately
    } else {
        // Process successful response
        val project = Json.decodeFromString<JsonObject>(response.content[0].text)
    }
} catch (e: Exception) {
    println("Request failed: ${e.message}")
}
```

---

## Implementation Notes

### Current Status

- All Project tools: **Implemented**
- All Issue tools: **Implemented**
- All Session tools: **Implemented**
- All Workflow tools: **Implemented** (custom `stages` are not stored)

### Limitations

1. **Task claiming** - Atomic for one server process per database only
2. **Canceled dependencies** - Keep blocking a task until removed
3. **Workflow stages** - Stages are issue statuses; custom stages are not stored
4. **Resources** - Read-only; `cycletime://tasks/next` and the workflow resources return placeholder data. Use the tools instead
5. **Filtering and pagination** - Only `list_issues` has filters (`projectId`, `status`); no list operation has pagination

### Future Enhancements

Planned features referenced in the [MCP Resources Specification](./mcp-resources.md):

- Dependency graph resources
- Issue hierarchy resources
- Advanced filtering and search
- Resource subscriptions for real-time updates

---

## Testing Tools and Resources

### Using Claude Code Console

Test tools directly in Claude Code:

```
> Use create_project tool with name "Test Project"
> Read cycletime://projects resource
> Use create_issue tool with title "Test Issue" and projectId from previous response
```

### Using MCP Inspector

```bash
# List all available tools
mcp-inspector list-tools

# Call a tool
mcp-inspector call-tool create_project '{"name":"Test"}'

# Read a resource
mcp-inspector read-resource cycletime://projects
```

### Integration Testing

Example integration test flow:

1. Create project → verify with `get_project`
2. Create issue → verify with `list_issues`
3. Create session → verify with `list_active_sessions`
4. Read resources → verify data consistency
5. Update operations → verify changes persist

---

## Related Documentation

- [MCP Resources Specification](./mcp-resources.md) - Architecture and design patterns
- [Quick Start Guide](./quick-start.md) - Getting started with CycleTime
- [Best Practices](./best-practices.md) - Development guidelines
- [REST API Reference](./rest-api-reference.md) - HTTP endpoint documentation

---

## Version History

| Version | Date | Changes |
|---------|------|---------|
| 1.0 | 2025-10-03 | Initial implementation reference |

---

For questions or issues with MCP tools and resources, please refer to the troubleshooting section in the [Quick Start Guide](./quick-start.md) or consult the [MCP Resources Specification](./mcp-resources.md) for architectural details.
