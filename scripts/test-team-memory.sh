#!/usr/bin/env bash
# Puts the worst cases on the shipped team setup (docker-compose.team.yml) with 10,000 tasks: the
# largest page, the largest tool answer and get_next_task, asked by 200 and by 1,000 callers who read
# their answers and who do not, while another person works from another address. Prints the server
# container's memory and fails if it was killed or restarted. MEMORY and JAVA_OPTIONS override the
# container's limit and the Java options, KINDS picks among page, get and next. Needs Docker, openssl, python3 and `./gradlew buildFatJar`.
# Linux only. It uses its own project name and removes its volumes.
set -euo pipefail
cd "$(dirname "$0")/.."

work=$(mktemp -d)
project=cycletime-team-memory-$$
export CYCLETIME_BASE_URL=https://tasks.example.com
export CYCLETIME_TLS_DIR=$work/tls
export CYCLETIME_HTTP_PORT=0 CYCLETIME_HTTPS_PORT=0
export SESSION_SECRET GITHUB_CLIENT_ID=not-used GITHUB_CLIENT_SECRET=not-used
SESSION_SECRET=$(openssl rand -hex 32)
token=ctp_$(openssl rand -hex 24)
# The longest description the server takes, in characters; change it here when that limit changes.
largest=${LARGEST:-65536}
quotes=$((largest < 500000 ? largest : 500000))

{
  echo "services:"
  echo "  cycletime:"
  # As shipped, which also keeps the file valid when nothing is overridden.
  echo "    restart: unless-stopped"
  if [ -n "${MEMORY:-}" ]; then echo "    mem_limit: $MEMORY"; fi
  if [ -n "${JAVA_OPTIONS:-}" ]; then
    echo "    environment:"
    echo "      JAVA_TOOL_OPTIONS: \"$JAVA_OPTIONS\""
  fi
} >"$work/override.yml"
compose() { docker compose -p "$project" -f docker-compose.team.yml -f "$work/override.yml" "$@"; }
cleanup() {
  docker rm -f "$project-person" >/dev/null 2>&1 || true
  compose down -v --remove-orphans >/dev/null 2>&1 || true
  rm -rf "$work"
}
trap cleanup EXIT

openssl req -x509 -newkey rsa:2048 -nodes -days 1 -subj /CN=tasks.example.com \
  -keyout "$work/key.pem" -out "$work/cert.pem" 2>/dev/null
mkdir "$work/tls"
cat "$work/cert.pem" "$work/key.pem" >"$work/tls/site.pem"
chmod 755 "$work" "$work/tls"
chmod 644 "$work/tls/site.pem"
cp scripts/team_memory_probe.py "$work/probe.py"

wait_for_server() {
  for _ in $(seq 1 90); do
    compose exec -T cycletime wget -q --spider http://cycletime-listen:47821/health 2>/dev/null && return 0
    sleep 1
  done
  echo "the server did not answer"
  compose logs --tail 40
  return 1
}

compose up -d --build --quiet-pull
wait_for_server

# Accounts 1 to 8 call, account 50 is the other person. Each account's token is also its web session.
people=""
for n in $(seq 1 8) 50; do
  hash=$(printf %s "$token$n" | sha256sum | cut -d' ' -f1)
  people+="INSERT INTO users(id, github_id, login, display_name, created_at)
      VALUES ('p$n', 1000 + $n, 'person$n', 'Person $n', CURRENT_TIMESTAMP);
    INSERT INTO memberships(team_id, user_id, role, created_at) VALUES ('t1', 'p$n', 'member', CURRENT_TIMESTAMP);
    INSERT INTO api_tokens(id, team_id, user_id, name, token_hash, created_at)
      VALUES ('pk$n', 't1', 'p$n', 'proof', '$hash', CURRENT_TIMESTAMP);
    INSERT INTO web_sessions(id_hash, user_id, created_at, expires_at)
      VALUES ('$hash', 'p$n', CURRENT_TIMESTAMP, DATEADD('DAY', 1, CURRENT_TIMESTAMP));
  "
done
id="'00000000-0000-4000-8000-' || LPAD(CAST"
ten="'10000000-0000-4000-8000-000000000000'"
columns="id, project_id, title, description, issue_type, status, priority, issue_number, created_at, updated_at"
# 10,000 tasks in chains of ten, then one with a long description of quotes and one of ampersands,
# which grow most on the way out: as a tool answer and as a page.
compose stop cycletime >/dev/null 2>&1
database=$(compose run --rm --no-deps -T --entrypoint sh cycletime -c 'ls /app/data/data/*.mv.db' | tr -d '\r')
compose run --rm --no-deps -T --entrypoint java cycletime -cp /app/cycletime-server.jar org.h2.tools.Shell \
  -url "jdbc:h2:file:${database%.mv.db};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE" -user "" -password "" -sql "
  INSERT INTO teams(id, name, created_at) VALUES ('t1', 'Proof', CURRENT_TIMESTAMP);
  $people
  INSERT INTO projects(id, name, status, project_key, next_issue_number, team_id, created_at, updated_at)
    VALUES ($ten, 'Ten thousand', 'active', 'TEN', 10003, 't1', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP);
  INSERT INTO issues($columns)
    SELECT $id(x AS VARCHAR), 12, '0'), $ten, 'Task number ' || x, REPEAT('lorem ipsum ', 200),
      'story', 'todo', 0, x, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP FROM SYSTEM_RANGE(1, 10000) AS t(x);
  INSERT INTO issue_dependencies(id, blocker_id, blocked_id, dependency_type, created_at)
    SELECT CAST(RANDOM_UUID() AS VARCHAR), $id(x - 1 AS VARCHAR), 12, '0'), $id(x AS VARCHAR), 12, '0'),
      'blocks', CURRENT_TIMESTAMP FROM SYSTEM_RANGE(2, 10000) AS t(x) WHERE MOD(x, 10) <> 1;
  INSERT INTO issues($columns) VALUES ($id(10001 AS VARCHAR), 12, '0'), $ten, 'Quotes', REPEAT('\"', $quotes),
    'story', 'todo', 0, 10001, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP);
  INSERT INTO issues($columns) VALUES ($id(10002 AS VARCHAR), 12, '0'), $ten, 'Ampersands', REPEAT('&', $largest),
    'story', 'todo', 0, 10002, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP);
  " >/dev/null
compose start cycletime >/dev/null 2>&1
wait_for_server

server=$(compose ps -q cycletime)
proxy=$(docker inspect -f "{{(index .NetworkSettings.Networks \"${project}_public\").IPAddress}}" "$(compose ps -q proxy)")
client() {
  docker run --rm --network "${project}_public" --ulimit nofile=20000 -v "$work/probe.py:/probe.py:ro" \
    python:3-alpine python -u /probe.py "$@"
}
# The container's memory controller, on the host.
cgroup() {
  local of
  of=/proc/$(docker inspect -f '{{.State.Pid}}' "$server")/cgroup
  if [ -f /sys/fs/cgroup/cgroup.controllers ]; then
    echo "/sys/fs/cgroup$(sed -n 's/^0:://p' "$of")"
  else
    echo "/sys/fs/cgroup/memory$(sed -n 's/^[0-9]*:memory://p' "$of")"
  fi
}

if [ -f /sys/fs/cgroup/cgroup.controllers ]; then version=2; else version=1; fi
echo "cgroup version $version, kernel $(uname -r), $(nproc) processors"
echo "server: $(docker inspect -f 'memory limit {{.HostConfig.Memory}} bytes' "$server"), $(docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' "$server" | grep JAVA_TOOL_OPTIONS)"
echo "one call of each kind:"
client check "$proxy" "$token"

failed=""
highest=0
for kind in ${KINDS:-page get next}; do
  for mode in stall read; do
    for count in 200 1000; do
      echo "== $kind: $count callers who $([ $mode = read ] && echo read || echo never read)"
      compose restart cycletime >/dev/null 2>&1
      wait_for_server
      group=$(cgroup)
      restarts=$(docker inspect -f '{{.RestartCount}}' "$server")
      since=$(date +%s)
      docker run -d --name "$project-person" --network "${project}_public" -v "$work/probe.py:/probe.py:ro" \
        python:3-alpine python -u /probe.py person "$proxy" "${token}50" >/dev/null
      client $mode "$proxy" $kind $count "$token" "$([ $mode = read ] && echo 90 || echo 30)" &
      callers=$!
      kills=0
      sockets=0
      most=0
      own=0
      if [ $version = 2 ]; then used=memory.peak; else used=memory.max_usage_in_bytes; fi
      while kill -0 $callers 2>/dev/null; do
        if [ $version = 2 ]; then
          now=$(awk '$1=="oom_kill"{print $2}' "$group/memory.events" 2>/dev/null || true)
          held=$(awk '$1=="sock"{print $2}' "$group/memory.stat" 2>/dev/null || true)
          # What the process itself holds; the peak also counts files the kernel could drop.
          anon=$(awk '$1=="anon"{print $2}' "$group/memory.stat" 2>/dev/null || true)
          if [ "${anon:-0}" -gt "$own" ]; then own=$anon; fi
          if [ "${now:-0}" -gt "$kills" ]; then kills=$now; fi
          if [ "${held:-0}" -gt "$sockets" ]; then sockets=$held; fi
        fi
        # Sampled, because a restart starts the count again.
        now=$(cat "$group/$used" 2>/dev/null || echo 0)
        if [ "${now:-0}" -gt "$most" ]; then most=$now; fi
        sleep 0.5
      done
      wait $callers || echo "  the callers ended with an error"
      docker logs "$project-person" 2>&1 | awk '
        /^200 /{ok++; if ($2 > slowest) slowest = $2; next} {other[$1]++; n++}
        END { printf "  person: %d of %d answered 200, slowest %.2f s", ok, ok + n, slowest
              for (o in other) printf ", %d x %s", other[o], o; printf "\n" }'
      docker rm -f "$project-person" >/dev/null
      now=$(cat "$group/$used" 2>/dev/null || echo 0)
      if [ "${now:-0}" -gt "$most" ]; then most=$now; fi
      if [ $version = 2 ]; then
        events=$(tr '\n' ' ' <"$group/memory.events" 2>/dev/null || echo "not readable")
      else
        events="(cgroup v1 has no memory.events)"
      fi
      killed=$(docker events --since "$since" --until "$(date +%s)" --filter "container=$server" --filter event=oom | wc -l)
      again=$(($(docker inspect -f '{{.RestartCount}}' "$server") - restarts))
      limit=$(docker inspect -f '{{.HostConfig.Memory}}' "$server")
      echo "  $used $((most / 1048576)) MB ($((most * 100 / limit))% of the limit); seen up to $((own / 1048576)) MB of the process's own and $((sockets / 1048576)) MB of socket buffers"
      if [ $((most * 100 / limit)) -gt "$highest" ]; then highest=$((most * 100 / limit)); fi
      echo "  memory.events $events(oom_kill seen: $kills, oom events from Docker: $killed)"
      echo "  restarts: $again, out of memory in the log so far: $(docker logs "$server" 2>&1 | grep -c 'java.lang.OutOfMemoryError' || true)"
      if [ "$again" != 0 ]; then docker logs "$server" 2>&1 | grep -m1 -A3 'OutOfMemoryError' | cut -c1-200; fi
      if [ "$kills" != 0 ] || [ "$killed" != 0 ] || [ "$again" != 0 ]; then
        failed+=" $kind/$mode/$count"
        wait_for_server
      fi
    done
  done
done
echo "highest peak of all scenarios: $highest% of the limit"
if [ -n "$failed" ]; then
  echo "FAILED, the server was killed or restarted:$failed"
  exit 1
fi
echo PASSED
