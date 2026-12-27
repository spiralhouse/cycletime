---
title: "Logs, health and metrics"
type: guide
domain: [operations, observability]
description: "Where CycleTime logs, what the health address says, and which metrics a server offers to Prometheus"
dependencies: []
related: [../getting-started/configuration-guide.md, ../../operations/deployment-guide.md, ../team-server.md]
keywords: [logs, health, metrics, prometheus, monitoring]
estimated_time: 5 minutes
difficulty: intermediate
last_updated: 2026-12-27
---

# Logs, health and metrics

CycleTime sends no usage data anywhere. What is described here stays on the machine unless you collect it.

## Logs

| File in `~/.cycletime/logs` | Content |
|---|---|
| `cycletime.log` | The server's log |
| `server.out` | What the background server printed |
| `last-start-error.txt` | Why the last start failed, if it did |

`CYCLETIME_LOG_LEVEL=DEBUG` gives more detail; restart the server for it. In a container, `docker logs` shows the same.

Logs can contain folder names and task titles. Look through them before you share them.

## Health

```bash
curl http://127.0.0.1:47821/health
```

Status 200 with `"status": "healthy"` means that the server and its database work. This address needs no token and says nothing about your data.

## Metrics

`/metrics` is in the format of Prometheus and needs the token:

```bash
curl -H "Authorization: Bearer $(cat ~/.cycletime/token)" http://127.0.0.1:47821/metrics
```

| Name | Meaning |
|---|---|
| `cycletime_mcp_tool_invocations_total` | Calls of tools |
| `cycletime_mcp_tool_errors_total` | Calls that failed |
| `cycletime_mcp_tool_duration_seconds` | How long they took |
| `cycletime_mcp_active_sessions` | Open MCP sessions |
| `ktor_http_server_requests_seconds` | How long HTTP requests took |
| `jvm_...`, `process_...`, `system_...` | Memory, threads and CPU |

For Prometheus:

```yaml
scrape_configs:
  - job_name: cycletime
    authorization:
      credentials_file: /path/to/token
    static_configs:
      - targets: ['127.0.0.1:47821']
```

`METRICS_ENABLED=false` turns the page off.
