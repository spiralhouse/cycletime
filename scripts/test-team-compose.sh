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
export CYCLETIME_TLS_DIR=$work/tls
export CYCLETIME_HTTP_PORT=0 CYCLETIME_HTTPS_PORT=0
export SESSION_SECRET GITHUB_CLIENT_ID=not-used GITHUB_CLIENT_SECRET=not-used
SESSION_SECRET=$(openssl rand -hex 32)
token=ctp_$(openssl rand -hex 24)
# The token of the n-th of 50 people is the first one followed by the number.
people=""
for n in $(seq 1 50); do
  people+="INSERT INTO users(id, github_id, login, display_name, created_at)
      VALUES ('p$n', 1000 + $n, 'person$n', 'Person $n', CURRENT_TIMESTAMP);
    INSERT INTO memberships(team_id, user_id, role, created_at) VALUES ('t1', 'p$n', 'member', CURRENT_TIMESTAMP);
    INSERT INTO api_tokens(id, team_id, user_id, name, token_hash, created_at)
      VALUES ('pk$n', 't1', 'p$n', 'proof', '$(printf %s "$token$n" | sha256sum | cut -d' ' -f1)', CURRENT_TIMESTAMP);
  "
done
compose() { docker compose -p "$project" -f docker-compose.team.yml "$@"; }
cleanup() {
  compose down -v --remove-orphans >/dev/null 2>&1 || true
  rm -rf "$work"
}
trap cleanup EXIT

openssl req -x509 -newkey rsa:2048 -nodes -days 1 -subj /CN=tasks.example.com \
  -keyout "$work/key.pem" -out "$work/cert.pem" 2>/dev/null
mkdir "$work/tls"
cat "$work/cert.pem" "$work/key.pem" >"$work/tls/site.pem"
chmod 755 "$work/tls"
chmod 644 "$work/tls/site.pem"
cp scripts/team_compose_probe.py "$work/probe.py"
chmod 755 "$work"

# Address of a service's container on one of the project's networks.
address() {
  docker inspect -f "{{(index .NetworkSettings.Networks \"${project}_$2\").IPAddress}}" "$(compose ps -q "$1")"
}
# Each client is a container of its own, so has its own address, on the proxy's public side.
client() {
  docker run --rm --network "${project}_public" --ulimit nofile=20000 -v "$work/probe.py:/probe.py:ro" \
    python:3-alpine python /probe.py "$@"
}
probe() {
  client probe "$(address proxy public)" "$1" "$token"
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

echo "== without a certificate folder"
if missing=$(CYCLETIME_TLS_DIR=$work/nothing compose up -d --build --quiet-pull 2>&1); then
  echo "it started"
  exit 1
fi
grep -o "bind source path does not exist[^\n]*" <<<"$missing" | head -1
compose down >/dev/null 2>&1
[ ! -e "$work/nothing" ]

compose up -d --build --quiet-pull
for _ in $(seq 1 60); do
  compose exec -T cycletime wget -q --spider http://cycletime-listen:47821/health 2>/dev/null && break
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
    VALUES ('k1', 't1', 'u1', 'proof', '$hash', CURRENT_TIMESTAMP);
  $people" >/dev/null
compose start cycletime >/dev/null
for _ in $(seq 1 60); do
  compose exec -T cycletime wget -q --spider http://cycletime-listen:47821/health 2>/dev/null && break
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
echo "== the server does not answer on the network it reaches GitHub through"
docker run --rm --network "${project}_outbound" python:3-alpine python -c "
import socket
try:
    socket.create_connection(('$(address cycletime outbound)', 47821), 5)
except ConnectionRefusedError:
    print('  refused')
else:
    raise SystemExit('  it answered')
"
echo "published ports of the server: $(docker inspect -f '{{json .HostConfig.PortBindings}}' "$(compose ps -q cycletime)")"

for count in 5000 15000; do
  echo "== $count half-sent connections against the proxy"
  python3 -I "$work/probe.py" hold "$(address proxy public)" 443 "$count" 45 &
  attacker=$!
  sleep 8
  probe 25
  wait "$attacker"
done
echo "== an office of 50 behind one address, while 15000 half-sent connections arrive from another"
python3 -I "$work/probe.py" hold "$(address proxy public)" 443 15000 70 &
attacker=$!
sleep 5
client office "$(address proxy public)" 60 "$token"
wait "$attacker"

echo "== more connections from one address than allowed (400)"
client limit "$(address proxy public)" 400 "$token"
sleep 12

echo "== one address does its worst with slow signed-in uploads, someone else works from another"
client uploads "$(address proxy public)" 2000 45 "${token}1" &
attacker=$!
sleep 10
probe 25
wait "$attacker"
sleep 12

echo "== anonymous bodies larger than the proxy's buffer, sent slowly"
client slow "$(address proxy public)" 200 &
slow=$!
sleep 2
probe 6
wait "$slow"

echo "== X-Forwarded-For cannot be faked"
client spoof "$(address proxy public)"

echo "== a renewed certificate is served after a reload"
served() {
  openssl s_client -connect "$(address proxy public):443" </dev/null 2>/dev/null | openssl x509 -noout -fingerprint -sha256
}
before=$(served)
openssl req -x509 -newkey rsa:2048 -nodes -days 1 -subj /CN=tasks.example.com \
  -keyout "$work/key.pem" -out "$work/cert.pem" 2>/dev/null
cat "$work/cert.pem" "$work/key.pem" >"$work/tls/site.pem"
compose kill -s HUP proxy >/dev/null 2>&1
sleep 3
[ "$(served)" != "$before" ]
echo "  yes"

echo "== the data moves to a new set-up by backup and restore"
compose stop cycletime >/dev/null 2>&1
compose run --rm --no-deps -T --entrypoint sh cycletime \
  -c 'java -jar /app/cycletime-server.jar backup /tmp/move.zip >&2 && cat /tmp/move.zip' >"$work/move.zip"
compose down -v >/dev/null 2>&1
compose run --rm --no-deps -T --entrypoint sh cycletime \
  -c 'cat >/tmp/move.zip && java -jar /app/cycletime-server.jar restore /tmp/move.zip' <"$work/move.zip"
compose up -d >/dev/null 2>&1
wait_for_server
echo "  restored into an empty volume:"
probe 0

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
# Around the proxy, from inside its own network, which only a test can do.
timeout 120 docker run --rm --name "${project}-inside" --network "${project}_internal" --ulimit nofile=20000 \
  -v "$work/probe.py:/probe.py:ro" python:3-alpine \
  python /probe.py hold "$(address cycletime internal)" 47821 15000 60 plain &
attacker=$!
for _ in $(seq 1 60); do
  [ "$(docker inspect -f '{{.RestartCount}}' "$server")" -gt 0 ] && break
  sleep 1
done
docker rm -f "${project}-inside" >/dev/null 2>&1 || true
wait "$attacker" 2>/dev/null || true
restarts=$(docker inspect -f '{{.RestartCount}}' "$server")
echo "  restarts: $restarts; out of memory in the log: $(docker logs "$server" 2>&1 | grep -c 'java.lang.OutOfMemoryError' || true)"
[ "$restarts" -gt 0 ]
wait_for_server
echo "  back, with the project created before:"
probe 3
echo PASSED
