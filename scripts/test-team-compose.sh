#!/usr/bin/env bash
# Proves the shipped team setup (docker-compose.team.yml) holds up: half-sent connections against the
# proxy leave /health and signed-in tool calls working, and a server that runs out of memory comes
# back with its data. Needs Docker, openssl, python3 and `./gradlew buildFatJar`. Linux only: it
# connects to the containers' own addresses. It uses its own project name and removes its volumes.
set -euo pipefail
cd "$(dirname "$0")/.."

work=$(mktemp -d)
project=cycletime-team-proof-$$
export CYCLETIME_BASE_URL=https://tasks.example.com
export CYCLETIME_TLS_PEM=$work/site.pem
export CYCLETIME_HTTP_PORT=0 CYCLETIME_HTTPS_PORT=0
export SESSION_SECRET GITHUB_CLIENT_ID=not-used GITHUB_CLIENT_SECRET=not-used
SESSION_SECRET=$(openssl rand -hex 32)
token=ctp_$(openssl rand -hex 24)
compose() { docker compose -p "$project" -f docker-compose.team.yml "$@"; }
cleanup() {
  compose down -v --remove-orphans >/dev/null 2>&1 || true
  rm -rf "$work"
}
trap cleanup EXIT

openssl req -x509 -newkey rsa:2048 -nodes -days 1 -subj /CN=tasks.example.com \
  -keyout "$work/key.pem" -out "$work/cert.pem" 2>/dev/null
cat "$work/cert.pem" "$work/key.pem" >"$work/site.pem"
chmod 644 "$work/site.pem"
cp scripts/team_compose_probe.py "$work/probe.py"
chmod 755 "$work"

# Address of a service's container on one of the project's networks.
address() {
  docker inspect -f "{{(index .NetworkSettings.Networks \"${project}_$2\").IPAddress}}" "$(compose ps -q "$1")"
}
# A client of its own, so with its own address, on the proxy's public side.
probe() {
  docker run --rm --network "${project}_public" -v "$work/probe.py:/probe.py:ro" python:3-alpine \
    python /probe.py probe "$(address proxy public)" "$1" "$token"
}
wait_for_server() {
  for _ in $(seq 1 60); do
    probe 0 >/dev/null 2>&1 && return 0
    sleep 2
  done
  echo "the server did not answer"
  compose logs --tail 40
  return 1
}

compose up -d --build --quiet-pull
for _ in $(seq 1 60); do
  compose exec -T cycletime wget -q --spider http://127.0.0.1:47821/health 2>/dev/null && break
  sleep 2
done

# Sign-in needs GitHub, so the first member and an access token go straight into the database.
compose stop cycletime >/dev/null
database=$(compose run --rm --no-deps -T --entrypoint sh cycletime -c 'ls /app/data/data/*.mv.db' | tr -d '\r')
hash=$(printf %s "$token" | sha256sum | cut -d' ' -f1)
compose run --rm --no-deps -T --entrypoint java cycletime -cp /app/cycletime-server.jar org.h2.tools.Shell \
  -url "jdbc:h2:file:${database%.mv.db};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE" -user "" -password "" -sql "
  INSERT INTO users(id, github_id, login, display_name, created_at) VALUES ('u1', 1, 'owner', 'Owner', CURRENT_TIMESTAMP);
  INSERT INTO teams(id, name, created_at) VALUES ('t1', 'Proof', CURRENT_TIMESTAMP);
  INSERT INTO memberships(team_id, user_id, role, created_at) VALUES ('t1', 'u1', 'owner', CURRENT_TIMESTAMP);
  INSERT INTO api_tokens(id, team_id, user_id, name, token_hash, created_at)
    VALUES ('k1', 't1', 'u1', 'proof', '$hash', CURRENT_TIMESTAMP);" >/dev/null
compose start cycletime >/dev/null
for _ in $(seq 1 60); do
  compose exec -T cycletime wget -q --spider http://127.0.0.1:47821/health 2>/dev/null && break
  sleep 2
done

docker run --rm --network "${project}_public" -v "$work/probe.py:/probe.py:ro" python:3-alpine python -c "
import asyncio, sys
sys.argv = ['x', 'hold', 'x', '1', '0', '0']
exec(open('/probe.py').read().split('if sys.argv[1]')[0])
answer = asyncio.run(ask('$(address proxy public)', 443, tool('$token', 'project_create_project', {'name': 'PROOF', 'key': 'PROOF'})))
assert '\"isError\":true' not in answer and 'PROOF' in answer, answer
"
wait_for_server
echo "published ports of the server: $(docker inspect -f '{{json .HostConfig.PortBindings}}' "$(compose ps -q cycletime)")"

for count in 5000 15000; do
  echo "== $count half-sent connections against the proxy"
  python3 -I "$work/probe.py" hold "$(address proxy public)" 443 "$count" 45 &
  attacker=$!
  sleep 8
  probe 25
  wait "$attacker"
done
echo "server restarts so far: $(docker inspect -f '{{.RestartCount}}' "$(compose ps -q cycletime)")"

echo "== the server runs out of memory"
cat >"$work/small-heap.yml" <<'YML'
services:
  cycletime:
    environment:
      JAVA_TOOL_OPTIONS: "-Xmx64m -XX:+ExitOnOutOfMemoryError"
YML
compose -f "$work/small-heap.yml" up -d cycletime >/dev/null
wait_for_server
server=$(compose ps -q cycletime)
# Around the proxy, from the host, which only a test can do.
timeout 120 python3 -I "$work/probe.py" hold "$(address cycletime outbound)" 47821 15000 60 plain &
attacker=$!
for _ in $(seq 1 60); do
  [ "$(docker inspect -f '{{.RestartCount}}' "$server")" -gt 0 ] && break
  sleep 1
done
kill "$attacker" 2>/dev/null || true
wait "$attacker" 2>/dev/null || true
restarts=$(docker inspect -f '{{.RestartCount}}' "$server")
echo "  restarts: $restarts; out of memory in the log: $(docker logs "$server" 2>&1 | grep -c 'java.lang.OutOfMemoryError' || true)"
[ "$restarts" -gt 0 ]
wait_for_server
echo "  back, with the project created before:"
probe 3
echo PASSED
