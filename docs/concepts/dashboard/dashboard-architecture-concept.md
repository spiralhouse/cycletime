---
title: "How the web pages are built"
type: concept
domain: [ui, architecture, dashboard]
description: "How the server renders the dashboard and other pages, how they stay up to date, and the rules for changing them"
dependencies: []
related: [../../guides/dashboard/using-the-dashboard.md, ../../reference/api/dashboard-api.md, ../../architecture/decisions/ADR-010-launch-architecture.md]
keywords: [dashboard, html, htmx, css, ktor, live-update, content-security-policy]
audience: [developers]
last_updated: 2026-12-28
---

# How the web pages are built

The server renders finished HTML. There is one stylesheet, one small script and htmx, and all of them ship inside the program. There is no Tailwind, no build step for the front end and nothing from another host. Every page also works without scripts.

What the pages do for a user is in [Dashboard and Settings](../../guides/dashboard/using-the-dashboard.md).

## The parts

```mermaid
graph TB
    Browser -->|page, form, live part| Pages[dashboard/routes: which data, which answer]
    Pages --> Service[DashboardApplicationService: reads and moves]
    Pages --> Views[dashboard/views: HTML of one part]
    Pages --> Frame[web: page frame, live part, files, errors]
    Service --> Tasks[The same task services the agent uses]
```

| Package | Holds |
|---|---|
| `web` | What every page needs: `Page` (frame, header, theme, security headers), `Live`, `Assets`, error pages |
| `dashboard/routes` | `DashboardPages.kt` for pages, `DashboardRoutes.kt` for the [JSON API](../../reference/api/dashboard-api.md) |
| `dashboard/views` | HTML, written with kotlinx.html |
| `settings` | The settings pages and their API |
| `src/main/resources/static/assets` | `app.css`, `app.js`, `htmx.min.js`, `favicon.svg` |

The sign-in and account pages of a team server still have a frame of their own, in `accounts/web/Layout.kt`.

The dashboard has no rules of its own. A move goes through the same service as a change by an agent, so a blocked task cannot start here either. Nothing is cached: each request reads the database.

## How a page stays up to date

The part of a page that can change is wrapped in `Live`. The browser asks for it again every 5 seconds and names the version it has, which is a hash of the HTML.

```mermaid
sequenceDiagram
    Browser->>Server: GET the page
    Server-->>Browser: whole page, live part version a1
    Browser->>Server: GET the same address, live=a1
    Server-->>Browser: 204, nothing changed
    Note over Server: an agent finishes a task
    Browser->>Server: GET the same address, live=a1
    Server-->>Browser: new live part, version b2
```

`app.js` holds the requests back while the tab is hidden, a menu in the live part has the focus or a card is being dragged.

## How a change works

Each change is an ordinary form with a POST. The form names the status the user saw.

- Without scripts, a move that worked answers with a redirect to the page.
- With htmx, the answer is the new live part and a message.
- A move that is refused answers 409. The answer shows the page as it really is, and why.

Dragging a card does the same as the button in its **Move** menu.

## Rules for changes

- **No other hosts.** The content security policy allows only our own files. It also blocks inline scripts, inline styles and `eval`. Do not loosen it.
- **Scripts are an extra.** Build it with links and forms first.
- **Escape text.** kotlinx.html does that. Do not put text from tasks into `unsafe`.
- **Colors come from the variables at the top of `app.css`.** Each has a light and a dark value.
- **Never by color alone.** Say the state in words too.
- **Use `getPage` and `postPage`** for new pages. They turn a failure into a readable page.
- **To use a new file,** add it to the list in `Assets.kt`. `Assets.url` gives an address that changes with the content, so browsers can keep the file.

## Tests

`dashboardServer { ... }` in `DashboardTestServer.kt` starts the real application with a database in memory and a signed-in browser. `asAgent` does what an agent would do meanwhile, and `submit` sends a form.

| Test | Covers |
|---|---|
| `DashboardPagesTest` | Pages, sign-in, security headers, moves, live updates |
| `DashboardPagingTest` | Long lists |
| `TeamDashboardTest` | What each member of a team sees |
| `DashboardRoutesIntegrationTest` | The JSON API |
| `SettingsTest`, `TeamSettingsTest` | Settings |

```bash
./gradlew integrationTest --tests "*Dashboard*"
```

The pages before December 2026 used mockups, Tailwind and a cache. Their documents are in the [archive](../../archive/pre-launch/README.md).
