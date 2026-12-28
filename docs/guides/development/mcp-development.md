---
title: "MCP Development Guide"
type: guide
domain: [development, mcp, protocol]
description: "How to add and test MCP tools and resources in CycleTime"
dependencies: [development-setup.md, ../../concepts/mcp/mcp-protocol-concepts.md]
related: [../../reference/mcp-tools.md, ../testing/parallel-testing-guide.md]
keywords: [mcp, development, server, tools, resources, protocol]
estimated_time: 20 minutes
difficulty: advanced
status: complete
last_updated: 2026-12-28
---

# MCP Development Guide

How the MCP server is put together, and how to add a tool or a resource to it. The tools that exist
today are listed in the [MCP tools reference](../../reference/mcp-tools.md).

All paths below are relative to `src/main/kotlin/io/spiralhouse/cycletime/` unless they start with `src/`.

## How a Call Travels

```mermaid
flowchart LR
    Client[Claude Code] -->|POST /mcp| Handler[StreamableHttpHandler]
    Handler --> Tools[Tool providers]
    Handler --> Resources[Resource providers]
    Tools --> Services[Application services]
    Resources --> Services
    Services --> Repositories --> H2[(H2)]
```

- `mcp/sdk/MCPSdkRouting.kt` collects the providers and serves `/mcp`: `POST` for requests. `GET`
  answers 405: the server sends nothing on its own, so it offers no event stream.
- `mcp/sdk/StreamableHttpHandler.kt` checks the request and its session, and answers `initialize`,
  `ping`, `tools/list`, `tools/call`, `resources/list`, `resources/templates/list` and
  `resources/read`.
- `mcp/tools/` holds the tool providers, `mcp/providers/` the resource providers.
- `mcp/sdk/MCPSdkServer.kt` registers the same providers with the MCP Kotlin SDK's server object. The
  `/mcp` route does not use that object, so a provider registered only there is not reachable.

Tools and resources call application services, never repositories or tables. The services keep teams
apart and respect the tasks other sessions hold.

## Adding a Tool

### 1. Write the Provider

A provider groups tools under a namespace. A client sees `{namespace}_{name}`, so `list_labels` in the
namespace `label` becomes `label_list_labels`.

This example is not part of the product. It would be `mcp/tools/LabelToolProvider.kt`:

```kotlin
package io.spiralhouse.cycletime.mcp.tools

import io.spiralhouse.cycletime.application.services.IssueApplicationService
import io.spiralhouse.cycletime.application.services.WorkspaceService

class LabelToolProvider(
    private val issueService: IssueApplicationService,
    private val workspaces: WorkspaceService
) : ToolProvider {

    override val namespace: String = "label"

    private val definitions by lazy {
        listOf(
            tool(
                "list_labels",
                "List labels",
                "Labels used in a project, with the number of tasks that have each.",
                listOf(text("project", "Key, name or id. Default: this folder's"), integer("atLeast")),
                workspaces,
                ToolHints(readOnly = true, idempotent = true)
            ) { args ->
                val project = workspaces.resolve(args.text("project"))
                val atLeast = args.int("atLeast") ?: 1
                val counts = issueService.board().graph.byId.values
                    .filter { it.projectId == project.id }
                    .flatMap { it.labels }
                    .groupingBy { it }
                    .eachCount()
                    .filterValues { it >= atLeast }
                compact(
                    "project" to project.key,
                    "labels" to counts.toSortedMap().map { (label, tasks) ->
                        compact("name" to label, "tasks" to tasks)
                    }
                )
            }
        )
    }

    override fun getAsyncTools(): List<Tool> = definitions
}
```

`DefaultProjectToolProvider`, `DefaultIssueToolProvider` and `DefaultSessionToolProvider` are built the
same way. For a tool that changes something, start from `create_project` in the first of them.

### 2. Use the Building Blocks

They are in `mcp/tools/ToolSupport.kt`.

**`tool(name, title, description, params, workspaces, hints) { args -> ... }`** builds the `Tool`: the
JSON schema from the parameters, the checks on the arguments, and the handler. Each call also marks the
calling session as alive. The block returns the answer as a `JsonObject`. The title is what a
permission prompt shows.

**Parameters** describe the schema:

| Function | JSON type | Can be required |
|---|---|---|
| `text(name, description, required)` | string | yes |
| `choice(name, values, required)` | string with an `enum` | yes |
| `integer(name, description)` | integer | no |
| `flag(name, description)` | boolean | no |
| `texts(name, description)` | array of strings | no |

**`args`** reads the values:

| Call | Result |
|---|---|
| `args.required("name")` | The text; refuses the call if it is missing or blank |
| `args.text("name")` | The text, or null if missing or blank |
| `args.int("name")` | A whole number or null; refuses anything else |
| `args.flag("name")` | True only for `true` |
| `args.list("name")` | A list of strings; a single string counts as a list of one |
| `args.objects("name")` | A list of objects; refuses the call if it is missing |
| `args.has("name")`, `args.clears("name")` | Whether the field was sent, and whether it was sent to empty the value |

An argument that is not in the list of parameters is refused, not ignored. The values of a `choice` are
not checked for you: convert them with something that refuses the rest, as `ProjectStatus.fromString`
does.

**`compact("field" to value, ...)`** builds the answer. It leaves out empty fields, puts every text except
`description` on one line, and shortens titles and names. Use it for anything a person may have typed.

**`ToolHints`** tell the client what to expect: `readOnly`, `idempotent`, `destructive` and `alwaysLoad`.
The last one asks Claude Code to load the tool without a search step, so use it sparingly.

### 3. Refuse Clearly

Throw an exception with a message that says what to do next. The agent reads it.

| Thrown in the block | What the client gets |
|---|---|
| `ApplicationException`, `DomainException`, `IllegalArgumentException`, `RefusedException` | A result with `isError: true` and your message |
| Any other exception | A result with `isError: true` and a general message; the details go to the log |

`require(...)` throws an `IllegalArgumentException`, so it is enough for simple checks. An unknown tool
or a malformed request never reaches the provider; it is answered with a JSON-RPC error (`-32601` or
`-32602`).

### 4. Register It

Two files need the new provider.

In `infrastructure/di/Dependencies.kt`, provide it in `configureMCPDependencies`, and add
`resolve<LabelToolProvider>()` to the `toolProviders` list there:

```kotlin
provide<LabelToolProvider> {
    LabelToolProvider(issueService = resolve(), workspaces = resolve())
}
```

In `mcp/sdk/MCPSdkRouting.kt`, add it to the list that is served:

```kotlin
val labelToolProvider: LabelToolProvider by application.dependencies

val toolProviders = listOf(
    projectToolProvider,
    issueToolProvider,
    sessionToolProvider,
    labelToolProvider
)
```

The list of tools is built once, when the server starts. Restart the server to see a change, and
reconnect the client.

### 5. Update What Lists the Tools

- `StreamableHttpIntegrationTest` and `McpToolIntegrationTest` check the number of tools.
- Add the tool to the [MCP tools reference](../../reference/mcp-tools.md).

Every tool's name, description and schema costs each session context. Prefer a parameter on an existing
tool to a new tool, and keep descriptions short.

## Adding a Resource

A resource provider implements `ResourceProvider` from `mcp/resources/ResourceProvider.kt`. (The
interface of the same name in `mcp/providers/` only carries a name and a type.) The server uses three of
its functions:

- `listResources()` is called once, when the server starts, outside any request. Return fixed
  addresses and templates, such as `cycletime://projects` and `cycletime://projects/{id}`, and never
  anyone's data.
- `getResource(uri)` says whether this provider is responsible for the address. Return null if not.
- `readResource(uri)` returns the content as JSON text. An `IllegalArgumentException` means "not
  here": the server asks the next provider, and answers "Resource not found" if there is none.

The remaining functions have to be implemented too. Resources are read-only, so `updateResource` throws
an `UnsupportedOperationException`. `DefaultProjectResourceProvider` in
`mcp/providers/DefaultResourceProviders.kt` is a complete example.

Register it in the same two files as a tool provider, in the `resourceProviders` lists.

Resources that exist today:

| Address | Content |
|---|---|
| `cycletime://projects`, `cycletime://projects/{id}` | All projects, one project |
| `cycletime://issues`, `cycletime://issues/{id}` | All issues, one issue |
| `cycletime://sessions`, `cycletime://sessions/{id}`, `cycletime://sessions/active` | All sessions, one session, the active ones |

## Sessions

The first request without an `Mcp-Session-Id` header opens a session, and the response carries its id
in that header. The client sends it with every later request. A session id the server does not know is
refused, and the client then opens a new session.

- On a team server one person can open at most 120 sessions a minute. A local server sets no limit.
- Sessions are stored through `SessionApplicationService`. A provider does not need to read or write
  them.
- Who is calling, from which folder, and in which agent session is in `currentRequestContext()`
  (`application/context/RequestContext.kt`). The services read it themselves, and
  `workspaces.resolve(null)` uses it to find the project linked to the caller's folder.

## Testing

### Test a Tool over the Real Services

`ToolHarness` in `src/integrationTest/kotlin/io/spiralhouse/cycletime/integration/tasks/` runs the tools
over the real services and an in-memory H2, with a clock the test sets. Add your provider to its `tools`
list:

```kotlin
LabelToolProvider(issueService, workspaces)
```

Then call the tool as an agent does:

```kotlin
package io.spiralhouse.cycletime.integration.tasks

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.jsonObject

class LabelToolTest : StringSpec({
    lateinit var h: ToolHarness
    lateinit var agent: ToolHarness.Agent

    beforeEach {
        h = ToolHarness()
        agent = h.Agent("a")
        h.plan(agent)
        agent.call("issue_create_issue", "title" to "one", "labels" to listOf("api", "docs"))
        agent.call("issue_create_issue", "title" to "two", "labels" to listOf("api"))
    }
    afterEach { h.close() }

    "labels are counted, most used ones on request" {
        val all = agent.call("label_list_labels").list("labels").map { it.jsonObject.str("name") }
        all shouldBe listOf("api", "docs")

        val used = agent.call("label_list_labels", "atLeast" to 2).list("labels").single().jsonObject
        used.str("name") shouldBe "api"
        used.str("tasks") shouldBe "2"
    }

    "what cannot be meant is refused" {
        agent.refusal("label_list_labels", "atLeast" to "many") shouldContain "atLeast must be a whole number"
        agent.refusal("label_list_labels", "colour" to "red") shouldContain "Unknown field colour"
    }
})
```

`agent.call` fails the test if the tool refuses; `agent.refusal` returns the message and fails if it does
not. Create a second `h.Agent("b")` to test what another session sees.

### Test over HTTP

`testSDKApplication` starts the routing with the production wiring, so it also shows that the provider is
registered:

```kotlin
package io.spiralhouse.cycletime.integration.mcp

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.spiralhouse.cycletime.test.utils.MCPRequestBuilders
import io.spiralhouse.cycletime.test.utils.sendMCPRequest
import io.spiralhouse.cycletime.test.utils.testSDKApplication

class LabelToolHttpTest : StringSpec({
    "the label tool answers over HTTP" {
        testSDKApplication {
            client.sendMCPRequest(
                MCPRequestBuilders.buildToolCallRequest(
                    toolName = "project_create_project",
                    arguments = mapOf("name" to "App", "key" to "APP"),
                    id = 1
                )
            )
            val response = client.sendMCPRequest(
                MCPRequestBuilders.buildToolCallRequest(
                    toolName = "label_list_labels",
                    arguments = mapOf("project" to "APP"),
                    id = 2
                )
            )

            response.status shouldBe HttpStatusCode.OK
            response.bodyAsText() shouldContain "APP"
        }
    }
})
```

`ResourcesReadIntegrationTest` shows the same for resources. Team separation is tested in
`src/integrationTest/kotlin/io/spiralhouse/cycletime/accounts/CrossTenantTest.kt`.

Run only what you are working on:

```bash
./gradlew integrationTest --tests 'io.spiralhouse.cycletime.integration.tasks.LabelToolTest'
```

## Trying It Against a Running Server

A local server writes its port to `~/.cycletime/server.json` and its access token to
`~/.cycletime/token`:

```bash
PORT=$(jq .port ~/.cycletime/server.json)
curl -s "http://localhost:$PORT/mcp" \
  -H "Authorization: Bearer $(cat ~/.cycletime/token)" \
  -H "Content-Type: application/json" \
  -H "X-CycleTime-Workspace: $PWD" \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"project_list_projects","arguments":{}}}'
```

Each call like this opens a session. To stay in one, send the `Mcp-Session-Id` header of the first
response (`curl -i` shows it) with the next calls.

To see each request in the log, start the server with `CYCLETIME_LOG_LEVEL=DEBUG`. The log is
`~/.cycletime/logs/cycletime.log`.

### Common Problems

| What you see | Likely cause |
|---|---|
| `Method not found: label_list_labels` | The provider is missing from the list in `MCPSdkRouting.kt`, or the server was not restarted |
| The tool works over HTTP, but the client does not offer it | The client still has the old list; reconnect it |
| `Unknown field ... in ...` | The argument is not in the tool's list of parameters |
| `internal error ... See the server log` | The block threw an exception that is not one of the four in [Refuse Clearly](#3-refuse-clearly) |
| HTTP 403 `Invalid origin` | The request has an `Origin` header that is not allowed |
| HTTP 429 | More than 120 new sessions in a minute on a team server; send the session id |

## See Also

- [MCP tools reference](../../reference/mcp-tools.md): the tools and what they answer
- [Error messages](../troubleshooting/mcp/error-codes.md): what each error means
- [Recovery checklist](../troubleshooting/mcp/recovery-checklist.md): from a restart to restoring a backup
- [Testing standards](../../../.claude/shared/testing-standards.md): unit, integration and system tests
- [MCP specification](https://modelcontextprotocol.io/): the protocol itself
