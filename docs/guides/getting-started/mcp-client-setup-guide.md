---
title: "Connect without the plugin"
type: guide
domain: [getting-started, mcp]
description: "Register CycleTime as an MCP server by hand, for a program you built yourself or a client other than Claude Code"
dependencies: [installation-guide.md]
related: [configuration-guide.md, ../team-server.md, ../../reference/mcp-tools.md]
keywords: [mcp, client, setup, stdio, http, token]
estimated_time: 5 minutes
difficulty: intermediate
last_updated: 2026-12-27
---

# Connect without the plugin

Most people should [install the plugin](installation-guide.md). It does all of this and adds the commands. Use this page if you built the program yourself or use another MCP client.

## Over stdio

This is what the plugin does. `cycletime mcp` starts the background server when needed and passes messages on.

```bash
claude mcp add cycletime --scope user -- /path/to/cycletime mcp
claude mcp list
```

Most other clients take the same thing as JSON:

```json
{
  "mcpServers": {
    "cycletime": {
      "command": "/path/to/cycletime",
      "args": ["mcp"]
    }
  }
}
```

We test with Claude Code only.

CycleTime finds the project by the folder it is started in: the root of the git repository, or else the folder itself. A client that starts it somewhere else has to name the project in its calls.

## Over HTTP

A server that runs all the time, for example [in a container](../../operations/deployment-guide.md), can be reached over HTTP. Every request needs the token from the file `token` in the data folder:

```bash
claude mcp add --transport http cycletime http://127.0.0.1:47821/mcp --scope user \
  --header "Authorization: Bearer $(cat ~/.cycletime/token)"
```

The command writes the token into Claude Code's own settings, in plain text. Do not put it into a `.mcp.json` file that you commit.

Over HTTP, CycleTime does not know which folder you are in, so name the project if you have more than one. Sessions also cannot be told apart unless the client sends the header `X-CycleTime-Client-Session` with its own value for each session. For daily work, stdio is better.

## Team server

A team server uses personal tokens or a browser sign-in instead of the token file. See the [team server guide](../team-server.md).
