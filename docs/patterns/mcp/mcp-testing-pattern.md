---
title: "Testing the MCP tools"
type: pattern
domain: [mcp, testing]
description: "Three levels of tests for MCP tools: the service alone, the server over HTTP inside a test, and the real program over stdio"
dependencies: [../../concepts/testing/testing-strategy.md, ../../concepts/mcp/mcp-protocol-concepts.md]
related: [../testing/integration-test-pattern.md, ../testing/unit-test-pattern.md, ../../guides/troubleshooting/mcp/error-codes.md]
keywords: [mcp, testing, tools, json-rpc, stdio, bridge]
last_updated: 2026-12-27
---

# Testing the MCP tools

| Question | Level | Where |
|---|---|---|
| Is the rule right? | Service or domain class, without MCP | `src/test` |
| Does the tool take the right fields and answer in the right form? | The server in a test, over `/mcp` | `src/integrationTest/.../integration/mcp` |
| Does it work the way Claude Code uses it? | The built program over stdio | `scripts/exercise_mcp.py` |

Most tests belong to the first level. A tool should do little more than read its arguments, call a service and write the answer.

## The server in a test

`testSDKApplication` starts the real services and the `/mcp` route with a database in memory. It leaves out sign-in; tests about that start the whole application with `testModule()`.

```kotlin
class ProjectToolTest : StringSpec({
    "creating a project without a name is an error the agent can read" {
        testSDKApplication {
            val response = client.post("/mcp") {
                header("Content-Type", "application/json")
                setBody(
                    """{"jsonrpc":"2.0","id":1,"method":"tools/call",
                       "params":{"name":"project_create_project","arguments":{}}}"""
                )
            }

            response.status shouldBe HttpStatusCode.OK
            val result = Json.parseToJsonElement(response.bodyAsText()).jsonObject["result"]!!.jsonObject
            result["isError"]?.jsonPrimitive?.boolean shouldBe true
        }
    }
})
```

Look at `isError`, not only at the HTTP status. A tool that fails still answers with status 200.

Test for each tool:

- the normal case, and that the change is really stored: read it back with another tool
- a required field that is missing, and a field that does not exist
- an id that does not exist
- a change that a rule forbids

## The built program

This starts `cycletime mcp` as Claude Code does, so it also covers the bridge, starting the server and the token. It calls every tool once and fails if the build lacks something. It does not check that the answers are right.

```bash
./gradlew installDist
export CYCLETIME_HOME=$(mktemp -d)
python3 scripts/exercise_mcp.py --stdio build/install/cycletime/bin/cycletime mcp
build/install/cycletime/bin/cycletime stop
```

Always set `CYCLETIME_HOME` for this. Otherwise the test writes into your own tasks.

## Avoid

- Comparing the whole answer as text. Read the fields that matter.
- Checking only that an answer came. A tool that does nothing would pass.
- Waiting for a claim to expire. Move the `TimeProvider` forward.
