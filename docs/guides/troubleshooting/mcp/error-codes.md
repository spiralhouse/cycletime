---
title: "Error messages of the agent connection"
type: reference
domain: [troubleshooting, mcp]
description: "What the errors mean that CycleTime's launcher, bridge and MCP server return, and what to do about each"
dependencies: []
related: [recovery-checklist.md, ../../getting-started/troubleshooting.md, ../../../concepts/mcp/mcp-protocol-concepts.md]
keywords: [mcp, errors, json-rpc, bridge, launcher, troubleshooting]
last_updated: 2026-12-27
---

# Error messages of the agent connection

Three parts can report an error. The launcher is the script in the plugin. The bridge is `cycletime mcp`, which Claude Code talks to. The server is the background program with the data.

## A tool could not do what was asked

This is the usual case and not a fault of the connection. The result has `"isError": true` and a sentence that Claude can act on:

```json
{"content": [{"type": "text", "text": "No issue 'DS-99'. Use a key like ACME-12, or an id"}], "isError": true}
```

Other examples:

- `Unknown field idd in get_issue. Allowed: id`
- `Cannot complete DS-3: blockers are open: DS-2. Fix that, or pass force=true with a reason`

The change was not made.

## From the launcher

These are in Claude Code under `/mcp`.

| Message | What to do |
|---|---|
| `no CycleTime ... program has been released for ... yet` | There is no release for this version or machine. [Install before the release](../../getting-started/installation-guide.md#install-before-the-release). |
| `could not download ...` | Check the connection to GitHub and start a new session |
| `the downloaded ... does not match its checksum` | Try another network. If it stays, report it. |
| `neither curl nor wget is installed` | Install one of them |
| `CYCLETIME_BINARY is set to ..., which is not a program` | Correct the variable or remove it |

## From the bridge

| Code | Message | What to do |
|---|---|---|
| `-32000` | `CycleTime's server could not be started: ...` | The reason follows. See [recovery](recovery-checklist.md). |
| `-32000` | `CycleTime refused the request (HTTP ...)` | With 401: a program with another data folder has the port, or the token file was changed. Run `cycletime stop` and try again. |
| `-32000` | `The CycleTime server sent no answer` | Try again. If it stays, look at the log. |
| `-32700` | `Parse error` | The client sent something that is not JSON |
| `-32600` | `Not a request`, `No method`, `Empty batch` | The client sent an incomplete message |

If the server stops in the middle of a call that changes something, the bridge does not send the call again, because it may have worked. It says so, and Claude should check before it repeats the call.

## From the server

| Code | Message | Meaning |
|---|---|---|
| `-32601` | `Method not found: ...` | No such method, or no such tool |
| `-32602` | `Invalid params: ...` | A required part of the call is missing, for example the name of the tool |
| `-32603` | An internal error | Look at the log and [report it](https://github.com/spiralhouse/cycletime/issues) |
| `-32000` | `Resource not found: ...`, `Failed to read resource: ...` | No such resource, or it could not be read |

## HTTP answers

Only clients that connect without the bridge see these.

| Status | Meaning |
|---|---|
| `401` | No token, or the wrong one |
| `403` with `Host not allowed` | The request used a host name the server does not know. See `CYCLETIME_ALLOWED_HOSTS` in the [settings](../../getting-started/configuration-guide.md). |
