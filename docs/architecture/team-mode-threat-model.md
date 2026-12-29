---
title: "Team mode threat model: accounts, agent sign-in, tenancy and billing"
type: reference
domain: [security, accounts, billing]
description: "What team mode defends against, where each defence lives, which test shows it, and what is not covered"
dependencies: [decisions/ADR-010-launch-architecture.md]
related: [../guides/team-server.md]
keywords: [threat model, oauth, pkce, tenancy, csrf, webhook]
last_updated: 2026-12-28
---

# Team mode threat model

A starting point for a security review. It covers the `accounts` and `billing` packages. Settings,
dashboard and tracker sync have their own code and are only mentioned where they meet these.

## What is protected

- Each team's projects, tasks, dependencies, labels, sessions and audit entries, from other teams.
- Accounts: who may act as whom, and with which role.
- Billing: that only Stripe can say a team has paid.
- The server's secrets (session secret, GitHub client secret, Stripe key and webhook secret).

## Who attacks

A stranger on the internet; a signed-in person with no team; a member or admin of one team against
another team or a higher role; a removed member; a web page open in a member's browser; a malicious
OAuth client; someone who reads the database or the logs.

Out of scope: an operator of the server, TLS (ended by the operator's proxy), denial of service
beyond the request body limits and per-address rate limits, and GitHub or Stripe being compromised.

## Threats, defences and tests

Test files are under `src/integrationTest/kotlin/io/spiralhouse/cycletime/`.

| Threat | Defence | Code | Test |
|---|---|---|---|
| Cross-team read or write (IDOR, guessed ids and keys) | Repositories are wrapped in team mode and deny without a principal; agent credentials reach one team | `accounts/tenancy/` | `accounts/CrossTenantTest` enumerates tools, resources and routes with two teams |
| Stolen MCP session id | A session is its user's alone: anybody else gets the same 404 as for an unknown id, and ids of others are not listed | MCP transport and `accounts/tenancy/` | `CrossTenantTest` |
| Unauthenticated or teamless access | Every path needs a sign-in unless listed public; a user with no team does not authenticate | `TeamServer.secure` | `CrossTenantTest`, `OAuthFlowTest` |
| Session fixation | New server-side session at sign-in; `__Host-` cookie, HttpOnly, SameSite=Lax | `web/WebAuth.kt` | `WebPagesTest` |
| Login CSRF | Sign-in state bound to a cookie of the same browser | `web/SignInRoutes.kt` | `WebPagesTest` |
| CSRF | Per-session HMAC token and own `Origin` on every form; sign-out is POST; cross-site cookie writes refused at the gate | `web/WebAuth.kt`, `infrastructure/auth/Security.kt` | `WebPagesTest` |
| Open redirect | `return_to` only to paths on this server; OAuth redirects only to registered URIs (exact, any port on loopback) | `web/`, `oauth/RedirectUris.kt` | `WebPagesTest`, `OAuthFlowTest` |
| Stolen authorization code | PKCE S256 only, single use, two minutes, bound to client, redirect URI and resource | `oauth/OAuthService.kt` | `OAuthFlowTest` |
| Refresh token replay | Rotation; reuse revokes the whole grant and is audited | `oauth/OAuthService.kt` | `OAuthFlowTest` |
| Stolen refresh token kept alive by rotating it | A sign-in ends 90 days after consent | `oauth/OAuthService.kt` | `HardeningTest` |
| Huge or endless request bodies exhaust memory | Every body is read and counted before any handler: 16 KB for sign-in and OAuth, 1 MB otherwise (of `/mcp` up to 4 MB is read before more than 1 MB is refused); a shared budget for what is held at once, with one of its own for webhooks; 30 s to arrive, 10 s without a sign-in, 5 s for a webhook, which is refused unread without a signature header | `infrastructure/http/RequestBodyLimit.kt` | `integration/http/RequestBodyLimitTest`, `billing/WebhookAllowanceTest`, `HardeningTest` |
| One caller behind a shared address blocks everyone's token refresh | A presented token or code is counted by its own sign-in, made-up ones by address | `oauth/OAuthRoutes.kt` | `HardeningTest` |
| Token meant for another service | Tokens are bound to this server's `/mcp` resource | `oauth/`, `CredentialService.kt` | `OAuthFlowTest` |
| Consent forged or given for another team | Consent is a CSRF-protected form; the team must be one of the user's | `oauth/OAuthRoutes.kt` | `OAuthFlowTest` |
| Fetching client metadata used to reach internal hosts (including DNS rebinding) | https only, public addresses only, resolved once and connected to that address, certificate for the name, no redirects, 5 KB and time limit, only after sign-in | `oauth/ClientMetadata.kt` | `HardeningTest`, `OAuthFlowTest` (stranger) |
| Database read | Tokens, codes, sessions and invitations stored as SHA-256 of 256 random bits | `Secrets.kt` | `AccountServiceTest` |
| Secrets in logs | Codes, states, tokens, `return_to` and invitation paths redacted | `api/middleware/RequestLogging.kt` | review |
| Invitation reuse | Single use under concurrency, seven days, revocable, void when the inviter loses the role | `AccountService.kt` | `AccountServiceTest` |
| Privilege escalation | Role checks in the service, not the page; last owner cannot leave | `AccountService.kt` | `AccountServiceTest` |
| Removed member keeps access | Tokens and agent grants are revoked in the same transaction | `AccountService.kt` | `AccountServiceTest`, `OAuthFlowTest` |
| Guessing on sign-in and token endpoints | Per-address rate limits (in memory) | `RateLimiter.kt` | `OAuthFlowTest` |
| Names of people reach strangers, or a chosen name gives a teammate's agent instructions | Only people who share a team with the caller are named, by the name GitHub shows or their login, never an e-mail address or id; the name is cut to 40 letters, digits, spaces and . ' - _ | `accounts/tenancy/`, `OneLine.inSentence` | `HolderNamesTest`, `TenantRepositoriesTest`, `OneLineTest` |
| Server metrics reveal other teams' activity | `/metrics` needs the operator's token | `TeamServer.secure` | `CrossTenantTest` |
| Forged, replayed or late webhook | HMAC signature with 300 s tolerance, idempotent by event id, subscription re-read from Stripe | `billing/StripeWebhook.kt` | `BillingTest` |
| Unpaid team keeps writing | Repositories refuse writes; reads and export stay | `accounts/tenancy/`, `billing/` | `BillingTest`, `CrossTenantTest` |
| Accidental live charges | Live keys refused unless `CYCLETIME_ALLOW_LIVE_BILLING=true` | `billing/BillingConfig.kt` | `BillingTest` |

## Not covered: look here first

- Scoping is applied by wrappers, not by the database. Any code that uses an `Exposed*` repository or
  queries a table directly bypasses it. Search for both when reviewing new features.
- Settings, connection and sync tables are scoped by their own code.
- Background work runs with no principal and sees nothing unless it enters `asTeam`. The daily purge
  uses the unscoped repositories on purpose.
- Rate limits reset on restart. Behind a proxy without `CYCLETIME_TRUST_PROXY=true`, anonymous
  callers share one limit, so one of them can block new sign-ins and registrations (not refreshes).
  The server warns at start when its address is https and the setting is off.
- CycleTime does not cap open connections and its engine (CIO) has no setting for it. The shipped
  compose file therefore puts HAProxy in front and publishes no port of the server. Without a proxy,
  at 512 MB, 5,000 to 15,000 half-sent connections exhaust the heap or the open-file limit.
  `scripts/test-team-compose.sh` checks the shipped set-up.
- One address may hold 400 connections (an office shares one) and is cut off at 500. The proxy
  passes at most 1,000 requests to the server at once, so one address cannot use them all (with 1,000
  per address, slow signed-in uploads could). Many addresses together can still fill those 1,000, or
  the 8,000 connections the proxy takes. That stays open and is for the hoster's network protection.
- A task description is at most 65,536 characters over MCP, the API, the dashboard and sync. The one
  exception: a restored backup of an earlier version may hold longer ones. An answer with one of
  about a megabyte takes many times the memory: a few hundred such calls stopped a 512 MB server,
  and did not stop a 768 MB one in the same measurement (cgroup v1).
- A proxy that only passes bytes on, or none, leaves the server writing to whoever does not read:
  200 such connections, with no sign-in, exhaust the heap. The shipped proxy cuts a caller that
  stops reading off after a minute or two.
- An answer takes many times its size in memory while it is made. The server works on 8 requests of
  signed-in callers at once, one person on half of them; further ones wait or get 503
  (`accounts/WorkGate.kt`). Callers with several accounts can keep all places busy, and then others
  wait; just after a start, while Java warms up, that was up to 13 s in our measurement.
- Memory, measured: the shipped compose set-up with 10,000 tasks on GitHub's Linux (cgroup v2,
  which counts socket buffers), 200 and 1,000 callers from 8 accounts asking for the largest page,
  the largest tool answer and the next task, reading their answers or not, while another person
  worked. At 512 MB the peak was 425 MB (83 %, of which up to 35 MB socket buffers) and at 768 MB
  562 MB (73 %); neither restarted, and the other person was always answered, at the slowest in 3.0
  and 1.9 s. We ship 768 MB, because 83 % leaves too little room.
- MCP sessions are limited per signed-in person: 120 new a minute and 100 held, 10,000 held on the
  server. Past a limit the one idle longest is ended, from whoever holds most, and nobody is
  refused. The count is kept in memory and starts again with the server. When a full server ends the
  session of somebody who shares no team with the caller, its stored row stays and so does its hold
  on tasks, which lapses as usual; after a restart that session is accepted again from its owner.
- A request with two `Transfer-Encoding` header lines, the first of them `chunked`, is read as
  chunked and its connection stays open: the server's engine looks only at the first line. (With
  `Content-Length` beside `Transfer-Encoding` it is refused.) Behind the shipped HAProxy no such
  request arrives. Reached without a proxy that does the same, behind one that goes by the other
  line, the two could disagree about where the next request begins.
- CycleTime listens only on its network with the proxy. Whoever can attach a container there, or
  controls the Docker daemon, reaches it around the proxy, so the host must run no untrusted workload.
- `/health` counts uncollected garbage as memory in use and can answer 503 long after a burst.
- A webhook's sender is unknown until its body has arrived, so anybody can upload to
  `/billing/webhook` with a header shaped like a signature. Such a body has 5 s, and when the 8 MB
  for webhooks (or 4 uploads from one address) are taken, the oldest upload gives way to the new
  one. A real delivery is refused only if 8 MB of other uploads arrive, or 4 more from its own
  address begin, while it is still arriving; the sender then has to retry. From many addresses that
  takes bandwidth. Behind a proxy without `CYCLETIME_TRUST_PROXY=true` all callers have one address,
  and a steady stream of new uploads of over 16 KB can then displace real deliveries.
- A request with broken chunked framing is answered 400 by the server's engine. One that is refused
  before its body is read (no sign-in, no webhook signature) may get that refusal, the engine's 400,
  or a closed connection. None of them reaches a handler.
- A chunked request body that ends exactly between two chunks, without the final empty chunk, is
  taken as whole: the server's engine does not report it.
- With no `CYCLETIME_TEAM_CREATORS`, whoever signs in first may create the first team.
- Anyone with a GitHub account can create a user record; it reaches nothing without a team.
- An invitation link is a bearer secret: whoever opens it first joins with its role.
- Real GitHub and Stripe have not been exercised; both are stand-ins in tests.
