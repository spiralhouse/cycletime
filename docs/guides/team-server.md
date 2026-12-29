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
| `CYCLETIME_CONCURRENT_REQUESTS` | no | Requests of signed-in callers worked on at once, 8 unless set; see below |
| `CYCLETIME_TRUST_PROXY` | no | `true` behind your own proxy, so rate limits see the caller's address (the last `X-Forwarded-For` entry). Without it everyone behind the proxy shares one limit |
| `CYCLETIME_ALLOWED_HOSTS` | no | Extra host names the server answers to |
| `CYCLETIME_OAUTH_CLIENT_HOSTS` | no | Limit which hosts' client metadata documents are accepted |
| `CYCLETIME_METRICS_TOKEN` | no | At least 32 characters. `GET /metrics` answers only to `Authorization: Bearer <this>`; without it, to nobody |
| `RETENTION_PERIOD`, `RETENTION_ENABLE_AUTO_PURGE` | no | How long deleted items are kept, and whether they are ever removed. See [Deleted projects and tasks](#deleted-projects-and-tasks) |
| `STRIPE_SECRET_KEY`, `STRIPE_WEBHOOK_SECRET` | no | Both or neither. Without them nobody can subscribe, and the billing page says so |
| `CYCLETIME_ALLOW_LIVE_BILLING` | no | `true` allows a live Stripe key. Otherwise the server refuses to start with one |

The server refuses to start when a required setting is missing. There are no default secrets.
Set `CYCLETIME_TEAM_CREATORS` or sign in and create the first team straight after the first start:
until a team exists, whoever signs in first may create it.

## Starting it

A team server always runs behind a reverse proxy that ends TLS, limits connections and handles HTTP
itself, reading the server's answers as they come (one that only passes bytes on is not enough). The
setup that ships with CycleTime includes one. Without such a proxy, 200 connections that keep asking
and never read the answers stop the server, with no sign-in needed.

1. Put the certificate, followed by its private key, in `deploy/team/tls/proxy/site.pem`:

   ```bash
   mkdir -p deploy/team/tls/proxy
   cat fullchain.pem privkey.pem > deploy/team/tls/proxy/site.pem
   chmod 700 deploy/team/tls && chmod 755 deploy/team/tls/proxy && chmod 644 deploy/team/tls/proxy/site.pem
   ```

   The outer folder keeps other accounts on the machine away from the key; the proxy, which runs
   as its own user, has to read the two inside it. Without the `proxy` folder Compose stops with
   `bind source path does not exist`; without `site.pem` in it the proxy does not start and its log
   names the file (`docker compose -f docker-compose.team.yml logs proxy`). `CYCLETIME_TLS_DIR` names
   another folder.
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

The server belongs behind a proxy that forwards each request with one clear length; the HAProxy file
we ship does so.

- The proxy gives a request 10 seconds to arrive. A body too large for its 16 KB buffer is passed
  on while it arrives, and CycleTime gives such a body 10 seconds too unless the caller is signed in.
- Run the team server on a host or Docker daemon that no untrusted workload shares. CycleTime
  listens only on the network it shares with the proxy, but whoever can join a container to that
  network reaches it without the proxy and its limits.
- The proxy tells CycleTime each caller's address, replacing any `X-Forwarded-For` the caller sent.
- CycleTime gets 768 MB, half of it for the heap. If it runs out it exits and is started again.
  Under the heaviest load we put on it (10,000 tasks, up to 1,000 callers, many of them not reading
  their answers) it peaked at 562 MB; the machine needs room for that and for the proxy.
- `/health` answers `503` while more than 90 % of the heap is in use, garbage not yet collected
  included, so after a burst it can do so until Java next collects, on a quiet server perhaps long
  after. Nothing in this set-up restarts or cuts off the server for that (Docker only marks the
  container unhealthy); do not let a monitor or proxy of your own do so on this answer alone.
- CycleTime works on 8 requests of signed-in callers at once, one person on at most half of them;
  `CYCLETIME_CONCURRENT_REQUESTS` changes the number. Further requests wait their turn. One that
  would wait more than 20 seconds, or finds the queue full, is answered `503` before anything is
  done, so it is safe to send again. A higher number needs more memory.
- A request whose caller gives up while it waits for its turn is still carried out.
- "Download everything as JSON" runs once at a time per team; a second request meanwhile is
  answered `429`. A download still unfinished after 10 minutes is cut off.

`scripts/test-team-compose.sh` checks this set-up against floods of connections and running out of
memory.

### Connections from one address

A whole office often shares one address. A Claude Code session holds no connection while it is idle,
one while it works, and up to 8 for some seconds after calls made side by side; a browser showing the
dashboard 1, at most 6. The default of 400 connections from one address is enough for 50 people with
five sessions each, every session with a call under way at the same moment, and their browsers. A
larger office raises `CYCLETIME_CONNECTIONS_PER_ADDRESS` in `.env`. Keep it well under 1,000: that
is how many requests the proxy passes to CycleTime at once, and an address allowed that many can keep
everyone else waiting.

- Over the limit, a request is answered `429 Too Many Requests` with a sentence saying so.
- 100 connections further over, a new connection is closed at once.
- The proxy takes 8,000 connections in all. Beyond that a new connection waits until one is free.
- This keeps one address from crowding out the others. Many addresses together still can; that is
  for your host's network protection.
- Docker set-ups that hide the caller's address (rootless, or IPv6 without `ip6tables`) make
  everyone one address.

Signing in has its own limits per address: 30 sign-in requests and 10 new agent registrations a
minute. When a whole office connects at the same moment, some are asked to try again.

### Renewing the certificate

Write the new certificate and key to the same `site.pem`, then have the proxy load it without
dropping connections:

```bash
docker compose -f docker-compose.team.yml kill -s HUP proxy
```

Put both steps in your certificate tool's renewal hook. The proxy holds port 80 and redirects it to
https, so use a DNS challenge, or stop the proxy while a tool that needs the port runs.

### Updating the proxy

`docker-compose.team.yml` names one HAProxy version by digest, so it changes only when you change it.
For a newer one, pull it, put its tag and digest there, run `scripts/test-team-compose.sh`, then
start again with `up -d`:

```bash
docker pull haproxy:<version>-alpine
docker image inspect --format '{{index .RepoDigests 0}}' haproxy:<version>-alpine
```

### Backing up

The database is in the `cycletime-data` volume. A backup needs the server stopped for a moment:

```bash
docker compose -f docker-compose.team.yml stop cycletime
docker compose -f docker-compose.team.yml run --rm --no-deps -T --entrypoint sh cycletime \
  -c 'java -jar /app/cycletime-server.jar backup /tmp/b.zip >&2 && cat /tmp/b.zip' > backup.zip
docker compose -f docker-compose.team.yml start cycletime
```

### Moving an existing team server here

If you ran a team server with `java -jar` or `docker run`, bring its data along. Keep
`CYCLETIME_BASE_URL` and `SESSION_SECRET` as they were.

1. Stop the old server and write a backup. With the jar, run this with the same `CYCLETIME_HOME`:
   `java -jar cycletime-server.jar backup move.zip`. With `docker run` and a volume:

   ```bash
   docker stop cycletime
   docker run --rm -v cycletime-data:/app/data --entrypoint sh cycletime \
     -c 'java -jar /app/cycletime-server.jar backup /tmp/move.zip >&2 && cat /tmp/move.zip' > move.zip
   ```

2. Restore it into the new set-up, before or after its first start, with the server stopped:

   ```bash
   docker compose -f docker-compose.team.yml stop cycletime
   docker compose -f docker-compose.team.yml run --rm --no-deps -T --entrypoint sh cycletime \
     -c 'cat > /tmp/move.zip && java -jar /app/cycletime-server.jar restore /tmp/move.zip' < move.zip
   docker compose -f docker-compose.team.yml up -d
   ```

### With a proxy of your own

Run CycleTime with `HOST=127.0.0.1`, so that nothing reaches it around the proxy, and
`CYCLETIME_TRUST_PROXY=true`. The proxy must handle HTTP itself and read the answers as they come,
end TLS, set `X-Forwarded-For`, give a request a short time to arrive and limit connections per
address and in total.

```bash
CYCLETIME_MODE=team CYCLETIME_BASE_URL=https://tasks.example.com HOST=127.0.0.1 \
  CYCLETIME_TRUST_PROXY=true java -XX:+ExitOnOutOfMemoryError -jar cycletime-server.jar serve
```

Behind any proxy, `CYCLETIME_TRUST_PROXY=true` is required. Without it every caller seems to come from
the proxy's address and shares its limits: anybody can then block new sign-ins, and with a steady
stream of uploads to `/billing/webhook` can keep Stripe's updates about subscriptions from arriving
until Stripe delivers them again.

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
- Another MCP client has to speak protocol version 2025-06-18, or accept it from the server, which
  offers no other.
- A closed or reconnected Claude Code does not lock you out of a task it had started: your next
  session is told to start it again, and that moves it over. Teammates are refused while it is held
  ([who holds a task](../reference/next-task.md#who-holds-a-task)).
- For a machine without a browser, make an access token on the team's Access tokens page. It is
  shown once, belongs to one team, and stops working when revoked or when its owner leaves. Use it
  with `--header "Authorization: Bearer <token>"` on the `claude mcp add` command.

## Request sizes

The server reads at most 16 KB of a sign-in or OAuth request, and takes at most 1 MB of an MCP
message or anything else, and answers 413 beyond that. A proxy in front can set lower limits.

## Keeping teams apart

Every project belongs to one team. An agent sign-in or access token reaches exactly one team.
Tasks without a project and custom workflows are not available on a team server.

## Deleted projects and tasks

What a team deletes can be restored for 30 days. After that a clean-up removes it for good. It runs
as soon as the server starts, the first start included, and then once a day. So the first start
already removes everything that was deleted more than 30 days ago, for every team that has not
chosen another number.

- An owner chooses from 1 to 365 days for the team on the Settings page.
- `RETENTION_PERIOD` changes the 30 days for all teams that chose nothing, for example `P90D`. The
  server refuses to start with less than 1 day or more than 365.
- `RETENTION_ENABLE_AUTO_PURGE=false` turns the clean-up off for everyone.

A team whose trial or subscription has ended keeps its deleted items.

The same clean-up ends agent sessions that nobody has used for 7 days. The agent then opens a new one.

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
