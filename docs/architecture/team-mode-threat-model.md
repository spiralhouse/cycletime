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
beyond per-address rate limits, and GitHub or Stripe being compromised.

## Threats, defences and tests

Test files are under `src/integrationTest/kotlin/io/spiralhouse/cycletime/`.

| Threat | Defence | Code | Test |
|---|---|---|---|
| Cross-team read or write (IDOR, guessed ids and keys) | Repositories are wrapped in team mode and deny without a principal; agent credentials reach one team | `accounts/tenancy/` | `accounts/CrossTenantTest` enumerates tools, resources and routes with two teams |
| Stolen MCP session id | The session id gives nothing without a token of its own team | MCP transport and `accounts/tenancy/` | `CrossTenantTest` |
| Unauthenticated or teamless access | Every path needs a sign-in unless listed public; a user with no team does not authenticate | `TeamServer.secure` | `CrossTenantTest`, `OAuthFlowTest` |
| Session fixation | New server-side session at sign-in; `__Host-` cookie, HttpOnly, SameSite=Lax | `web/WebAuth.kt` | `WebPagesTest` |
| Login CSRF | Sign-in state bound to a cookie of the same browser | `web/SignInRoutes.kt` | `WebPagesTest` |
| CSRF | Per-session HMAC token and own `Origin` on every form; sign-out is POST; cross-site cookie writes refused at the gate | `web/WebAuth.kt`, `infrastructure/auth/Security.kt` | `WebPagesTest` |
| Open redirect | `return_to` only to paths on this server; OAuth redirects only to registered URIs (exact, any port on loopback) | `web/`, `oauth/RedirectUris.kt` | `WebPagesTest`, `OAuthFlowTest` |
| Stolen authorization code | PKCE S256 only, single use, two minutes, bound to client, redirect URI and resource | `oauth/OAuthService.kt` | `OAuthFlowTest` |
| Refresh token replay | Rotation; reuse revokes the whole grant and is audited | `oauth/OAuthService.kt` | `OAuthFlowTest` |
| Token meant for another service | Tokens are bound to this server's `/mcp` resource | `oauth/`, `CredentialService.kt` | `OAuthFlowTest` |
| Consent forged or given for another team | Consent is a CSRF-protected form; the team must be one of the user's | `oauth/OAuthRoutes.kt` | `OAuthFlowTest` |
| Fetching client metadata used to reach internal hosts | https only, public addresses only, no redirects, 5 KB and time limit, only after sign-in | `oauth/ClientMetadata.kt` | `OAuthFlowTest` (stranger); address rules need review |
| Database read | Tokens, codes, sessions and invitations stored as SHA-256 of 256 random bits | `Secrets.kt` | `AccountServiceTest` |
| Secrets in logs | Codes, states, tokens, `return_to` and invitation paths redacted | `api/middleware/RequestLogging.kt` | review |
| Invitation reuse | Single use under concurrency, seven days, revocable, void when the inviter loses the role | `AccountService.kt` | `AccountServiceTest` |
| Privilege escalation | Role checks in the service, not the page; last owner cannot leave | `AccountService.kt` | `AccountServiceTest` |
| Removed member keeps access | Tokens and agent grants are revoked in the same transaction | `AccountService.kt` | `AccountServiceTest`, `OAuthFlowTest` |
| Guessing on sign-in and token endpoints | Per-address rate limits (in memory) | `RateLimiter.kt` | `OAuthFlowTest` |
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
- Rate limits reset on restart. Behind a proxy without `CYCLETIME_TRUST_PROXY=true`, all callers
  share one limit.
- With no `CYCLETIME_TEAM_CREATORS`, whoever signs in first may create the first team.
- Anyone with a GitHub account can create a user record; it reaches nothing without a team.
- An invitation link is a bearer secret: whoever opens it first joins with its role.
- Real GitHub and Stripe have not been exercised; both are stand-ins in tests.
