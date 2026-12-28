---
title: "MCP Protocol Concepts"
type: concept
domain: [mcp, protocol, architecture]
description: "What the Model Context Protocol is, and which parts of it CycleTime uses"
dependencies: []
related: [../../patterns/mcp/streamable-http-transport-pattern.md, ../../patterns/mcp/json-rpc-pattern.md, ../../patterns/mcp/session-integration-pattern.md]
keywords: [mcp, protocol, resources, tools, sessions, json-rpc, claude-code]
audience: [developers, architects]
last_updated: 2026-12-28
---

# MCP Protocol Concepts

The Model Context Protocol (MCP) is an open protocol between an AI assistant and the programs it
works with. The assistant asks a server what it offers, and calls it by name. CycleTime is such a
server: through it, Claude Code reads and changes the tasks of your project.

## What a Server Can Offer

| Part of MCP | What it is | In CycleTime |
|---|---|---|
| Tools | Functions the assistant calls | 22 of them; this is how agents work with tasks |
| Resources | Read-only content behind an address | 7 addresses |
| Prompts | Text templates a person picks | None. The slash commands come from the [plugin](../../../plugin/README.md) |

### Tools

A tool has a name, a description, and a schema for its arguments. The names say what the tool is
about: `project_create_project`, `issue_start_issue`, `session_get_next_task`. The
[MCP tools reference](../../reference/mcp-tools.md) lists them all.

Projects and issues can be given by their short key, such as `DS` or `DS-3`. If a call names no
project, the one linked to the caller's folder is used.

### Resources

A resource is read by its address, such as `cycletime://projects`. The
[MCP resources reference](../../reference/api/mcp-resources-reference.md) lists the addresses. For
everyday work the tools are better: they answer shorter and know the folder's project.

## How They Talk

```mermaid
sequenceDiagram
    participant Client as Claude Code
    participant Server as CycleTime, /mcp

    Client->>Server: POST initialize
    Server-->>Client: capabilities, instructions, Mcp-Session-Id
    Client->>Server: POST tools/list
    Server-->>Client: names, descriptions, schemas
    Client->>Server: POST tools/call
    Server-->>Client: result
```

- **One address.** All requests are HTTP `POST`s to `/mcp` (the transport called Streamable HTTP).
  The answer is JSON, or a stream with one event if the client accepts only that. A `GET` with a
  session id opens an event stream; CycleTime sends nothing on it but a greeting.
- **Version.** CycleTime speaks version `2025-06-18` and also accepts clients that send
  `2025-03-26` in the `MCP-Protocol-Version` header.
- **On your own machine**, Claude Code starts a small bridge program that passes messages between
  its standard input and output and the local server. On a team server it connects to `/mcp` directly.

### Messages

Messages follow [JSON-RPC 2.0](https://www.jsonrpc.org/specification). A tool call and its answer:

```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "method": "tools/call",
  "params": {
    "name": "issue_start_issue",
    "arguments": {"id": "DS-3"}
  }
}
```

```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "result": {
    "content": [{"type": "text", "text": "{\"started\":\"DS-3\",\"title\":\"Build the checkout page\"}"}]
  }
}
```

There are two kinds of failure:

- **The tool refuses.** The answer is a result with `"isError": true`, and its text says why and what
  to do. The assistant reads it and can act on it.
- **The request is wrong**, for example an unknown tool. The answer has an `error` with a code and a
  message instead of a `result`. [Error messages](../../guides/troubleshooting/mcp/error-codes.md)
  explains them.

## Sessions

The answer to the first request carries an `Mcp-Session-Id` header, and the client sends it with each
later request. Sessions are kept in the database, so they outlive a restart of the server.

A session is not a sign-in. Every request also carries a token, and what a caller can see depends on
the token alone.

What a session does decide is who holds a task: while one session works on it, others are not offered
it. [The next-task rule](../../reference/next-task.md) has the rules.

## MCP or REST?

| | MCP | REST API |
|---|---|---|
| For | AI assistants | Scripts and other programs |
| Address | `/mcp` | `/api/v1/...` |
| Finding out what there is | `tools/list`, `resources/list` | [REST API reference](../../reference/api/rest-api-reference.md), `/openapi.yaml` |
| Project | The folder's, unless named | Always in the address |

Both use the same services and follow the same rules.

## See Also

- [MCP development guide](../../guides/development/mcp-development.md): adding a tool or a resource
- [Streamable HTTP transport pattern](../../patterns/mcp/streamable-http-transport-pattern.md)
- [Session integration pattern](../../patterns/mcp/session-integration-pattern.md)
- [MCP specification](https://modelcontextprotocol.io/): the protocol itself
