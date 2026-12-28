---
title: "Running a CycleTime team server"
type: guide
domain: [deployment, accounts, billing]
description: "How to run a shared CycleTime server with accounts, teams, agent sign-in and billing"
dependencies: []
related: [../architecture/decisions/ADR-010-launch-architecture.md]
keywords: [team mode, oauth, github, stripe, tenancy]
last_updated: 2026-12-27
---

# Running a CycleTime team server

Local mode (the default) is free and has no accounts. A team server is one shared CycleTime with
GitHub sign-in, teams, invitations, access tokens and billing.

## What you need

1. A public HTTPS address and a certificate for it, and Docker on the machine.
2. A GitHub OAuth app (GitHub, Settings, Developer settings, OAuth Apps). Set its
   **Authorization callback URL** to `<your address>/sign-in/callback`.
3. For billing, a Stripe account and its **test mode** keys.

## Settings

| Variable | Required | Meaning |
|---|---|---|
| `CYCLETIME_MODE` | yes | `team` |
| `CYCLETIME_BASE_URL` | yes | The address people and agents use, for example `https://tasks.example.com` |
| `SESSION_SECRET` | yes | At least 32 random characters, for example from `openssl rand -hex 32` |
| `GITHUB_CLIENT_ID`, `GITHUB_CLIENT_SECRET` | yes | From the OAuth app |
| `CYCLETIME_TEAM_CREATORS` | no | Comma-separated GitHub logins that may create teams, or `*` for anyone. Empty: only the first team can be created |
| `CYCLETIME_TRUST_PROXY` | no | `true` behind your own proxy, so rate limits see the caller's address (the last `X-Forwarded-For` entry). Without it everyone behind the proxy shares one limit |
| `CYCLETIME_ALLOWED_HOSTS` | no | Extra host names the server answers to |
| `CYCLETIME_OAUTH_CLIENT_HOSTS` | no | Limit which hosts' client metadata documents are accepted |
| `CYCLETIME_METRICS_TOKEN` | no | At least 32 characters. `GET /metrics` answers only to `Authorization: Bearer <this>`; without it, to nobody |
| `STRIPE_SECRET_KEY`, `STRIPE_WEBHOOK_SECRET` | no | Both or neither. Without them nobody can subscribe, and the billing page says so |
| `CYCLETIME_ALLOW_LIVE_BILLING` | no | `true` allows a live Stripe key. Otherwise the server refuses to start with one |

The server refuses to start when a required setting is missing. There are no default secrets.
Set `CYCLETIME_TEAM_CREATORS` or sign in and create the first team straight after the first start:
until a team exists, whoever signs in first may create it.

## Starting it

A team server always runs behind a reverse proxy. The proxy ends TLS and limits connections, which
CycleTime itself does not: a server that strangers can reach directly is stopped by a few thousand
idle connections. The setup that ships with CycleTime includes one.

1. Put the certificate and its private key, in that order, in `deploy/team/tls/site.pem`
   (`cat fullchain.pem privkey.pem > deploy/team/tls/site.pem`). Keep the folder readable by you
   alone (`chmod 700 deploy/team/tls`) and the file readable by the proxy (`chmod 644`).
2. Put the settings from the table above in a file named `.env` next to
   `docker-compose.team.yml`, readable by you alone, and do not commit it. The compose file sets
   `CYCLETIME_MODE` and `CYCLETIME_TRUST_PROXY` itself.
3. Build and start:

```bash
./gradlew buildFatJar
docker compose -f docker-compose.team.yml up -d --build
```

The proxy (HAProxy, `deploy/team/haproxy.cfg`) listens on ports 80 and 443. CycleTime publishes no
port: only the proxy reaches it. Its database is in the `cycletime-data` volume; back that up.

- The proxy passes a request on only once it has arrived, gives it 10 seconds to do so, takes 100
  connections at a time from one address and 8000 in all. Raise the first if many people share one
  address. Docker set-ups that hide the caller's address (rootless, or IPv6 without `ip6tables`)
  make everyone one address.
- CycleTime gets 512 MB, most of it for the heap. If it runs out it exits and is started again.

`scripts/test-team-compose.sh` checks this set-up: 15,000 half-sent connections, then a server that
runs out of memory.

### With a proxy of your own

Run CycleTime with `HOST=127.0.0.1`, so that nothing reaches it around the proxy, and
`CYCLETIME_TRUST_PROXY=true`. The proxy must end TLS, set `X-Forwarded-For`, give a request a short
time to arrive and limit connections per address and in total.

```bash
CYCLETIME_MODE=team CYCLETIME_BASE_URL=https://tasks.example.com HOST=127.0.0.1 \
  CYCLETIME_TRUST_PROXY=true java -XX:+ExitOnOutOfMemoryError -jar cycletime-server.jar serve
```

Set the other variables from the table the same way, from a secret store rather than a script in the
repository, and have your service manager restart the server when it exits.

## People and agents

- Sign in at `<address>/sign-in`. A signed-in person who belongs to no team sees nothing.
- Create a team, then invite people from its Members page. An invitation is a link that works once
  and lapses after seven days. CycleTime sends no email: pass the link on yourself.
- Roles: owners manage everything including billing; admins manage members and admins; members use
  the tasks. A team always keeps at least one owner.
- Connect Claude Code:

  ```bash
  claude mcp add --transport http cycletime https://tasks.example.com/mcp
  ```

  Then run `/mcp` in Claude Code and authenticate. The browser asks which team the agent may use.
  An agent stays signed in for 90 days, or until it has been idle for 30, then asks again.
- For a machine without a browser, make an access token on the team's Access tokens page. It is
  shown once, belongs to one team, and stops working when revoked or when its owner leaves. Use it
  with `--header "Authorization: Bearer <token>"` on the `claude mcp add` command.

## Request sizes

The server reads at most 16 KB of a sign-in or OAuth request, 4 MB of an MCP message and 1 MB of
anything else, and answers 413 beyond that. A proxy in front can set lower limits.

## Keeping teams apart

Every project belongs to one team. An agent sign-in or access token reaches exactly one team.
Tasks without a project and custom workflows are not available on a team server.

## Billing

$16 per member per month, with a 14-day free trial from the day the team is created.

1. Set `STRIPE_SECRET_KEY` to a test key (`sk_test_...`).
2. In the Stripe Dashboard add a webhook endpoint `<address>/billing/webhook` with the events
   `checkout.session.completed`, `customer.subscription.created`,
   `customer.subscription.updated`, `customer.subscription.deleted`, `invoice.paid` and
   `invoice.payment_failed`. Put its signing secret in `STRIPE_WEBHOOK_SECRET`.
3. Turn on the Customer Portal in the Dashboard (Settings, Billing, Customer portal), and do not let
   customers change the quantity there: CycleTime keeps it equal to the number of members.

The price is created on first use under the lookup key `cycletime_team_seat_monthly`.

When the trial or subscription ends, or a payment is more than seven days overdue, the team's
projects and tasks become read-only. Nothing is deleted or hidden, and an owner or member can
download it all as JSON from the billing page.
