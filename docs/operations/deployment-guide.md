---
title: "Run in Docker"
type: guide
domain: [operations, docker]
description: "Run CycleTime in a container for one person: volume, port, access token, connecting Claude Code, backup and update"
dependencies: []
related: [../guides/team-server.md, ../guides/getting-started/configuration-guide.md, ../guides/getting-started/mcp-client-setup-guide.md, ../guides/operations/release-process-guide.md]
keywords: [docker, container, volume, port, token, backup, compose]
estimated_time: 10 minutes
difficulty: intermediate
last_updated: 2026-12-27
---

# Run in Docker

For daily work with Claude Code, [install the plugin](../guides/getting-started/installation-guide.md) instead. It needs no Docker, finds your project by its folder, and starts and stops by itself. Use a container if you want CycleTime to run all the time.

This page is about one person on one machine. For several people, see the [team server guide](../guides/team-server.md).

## Build the image

There is no published image of this version yet. Build one from the repository. You need Java 21 for the first command.

```bash
./gradlew buildFatJar
docker build -t cycletime .
```

## Start

```bash
docker run -d --name cycletime --restart unless-stopped \
  -p 127.0.0.1:47821:47821 \
  -v cycletime-data:/app/data \
  cycletime
```

- **Keep `127.0.0.1:` in front of the port.** With `-p 47821:47821`, Docker opens the port to your whole network, on many systems past the firewall. The token is then all that protects your data, and it travels unencrypted.
- **Keep the volume.** Database, token and backups are in `/app/data`. Without a named volume, they are lost with the container.

If the plugin is in use on the same machine, port 47821 may be taken. Then use another one in both places:

```bash
docker run -d --name cycletime -e CYCLETIME_PORT=47900 \
  -p 127.0.0.1:47900:47900 -v cycletime-data:/app/data cycletime
```

The container and the plugin have separate data.

Or with Compose:

```yaml
services:
  cycletime:
    image: cycletime
    restart: unless-stopped
    ports:
      - "127.0.0.1:47821:47821"
    volumes:
      - cycletime-data:/app/data

volumes:
  cycletime-data:
```

## Check

```bash
curl http://127.0.0.1:47821/health
docker inspect --format '{{.State.Health.Status}}' cycletime
```

The server needs a few seconds. `/health` is the only page that answers without a sign-in.

## Connect Claude Code

The server makes a random token when it first starts. It stays the same as long as the volume does.

```bash
claude mcp add --transport http cycletime http://127.0.0.1:47821/mcp --scope user \
  --header "Authorization: Bearer $(docker exec cycletime cat /app/data/token)"
```

More about this: [connect without the plugin](../guides/getting-started/mcp-client-setup-guide.md#over-http).

## Open the dashboard

```bash
docker exec cycletime java -jar /app/cycletime-server.jar dashboard
```

This prints a link that works once, for five minutes. It works in your browser if the port is the same inside and outside the container.

## Back up and restore

```bash
docker exec cycletime java -jar /app/cycletime-server.jar backup /app/data/backups/today.zip
docker cp cycletime:/app/data/backups/today.zip .
```

The container can keep running. Do not copy the database file itself while it does.

To put a backup back, stop the container, restore into the volume and start it again:

```bash
docker stop cycletime
docker run --rm -i -v cycletime-data:/app/data --entrypoint sh cycletime \
  -c 'cat > /tmp/backup.zip && java -jar /app/cycletime-server.jar restore /tmp/backup.zip' < today.zip
docker start cycletime
```

The data that was there is saved to `/app/data/backups` first.

## Update

Build the new image, then replace the container. The data stays in the volume. If the database needs a change, CycleTime makes a backup first.

```bash
docker rm -f cycletime
```

Then run the start command again.

## Settings

The image sets `CYCLETIME_HOME=/app/data`, `CYCLETIME_PORT=47821` and `HOST=0.0.0.0`. `HOST` has to be like this, because Docker cannot reach an address that is private to the container. [All settings](../guides/getting-started/configuration-guide.md).

If you reach the server by a name other than `localhost`, it answers `Host not allowed`. Add the name: `-e CYCLETIME_ALLOWED_HOSTS=cycletime.home`.

## Problems

| What you see | What to do |
|---|---|
| `address already in use` | The plugin or another container has the port. Use another one, as above. |
| Everything answers `401` | The token is missing or belongs to another volume. Read it again with `docker exec`. |
| The projects are gone | The container runs with another volume. `docker volume ls` lists them. |
| It does not start | `docker logs cycletime` |
