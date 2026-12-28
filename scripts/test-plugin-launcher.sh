#!/bin/sh
# Tests plugin/bin/cycletime with a stand-in program: no network, no Java, no real CycleTime.
# Usage: scripts/test-plugin-launcher.sh [shell]     (shell that runs the launcher; default: sh)
set -u
repo=$(cd "$(dirname "$0")/.." && pwd)
shell=$(command -v "${1:-sh}") || { echo "no such shell: $1" >&2; exit 1; }
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
failures=0

ok() { echo "ok    $1"; }
not_ok() { echo "FAIL  $1"; [ -n "${2:-}" ] && printf '      %s\n' "$2"; failures=$((failures + 1)); }
check() { if [ "$2" = "$3" ]; then ok "$1"; else not_ok "$1" "expected [$3], got [$2]"; fi; }
contains() { case $2 in *"$3"*) ok "$1" ;; *) not_ok "$1" "[$2] does not contain [$3]" ;; esac; }
sha() { if command -v sha256sum >/dev/null; then sha256sum; else shasum -a 256; fi | awk '{ print $1 }'; }
leftovers() { find "$1" -name '.cycletime*' -o -name .lock 2>/dev/null; }

case $(uname -s)-$(uname -m) in
    Darwin-arm64) platform=macos-arm64 ;;
    Darwin-*) platform=macos-x64; [ "$(sysctl -n hw.optional.arm64 2>/dev/null)" = 1 ] && platform=macos-arm64 ;;
    Linux-aarch64) platform=linux-arm64 ;;
    *) platform=linux-x64 ;;
esac
asset=cycletime-9.9.9-$platform.gz

# A plugin whose launcher runs under the shell being tested
plugin=$work/plug\ in
mkdir -p "$plugin/bin" "$plugin/release" "$plugin/mcp" "$work/release" "$work/bin"
{ echo "#!$shell"; tail -n +2 "$repo/plugin/bin/cycletime"; } >"$plugin/bin/cycletime"
chmod +x "$plugin/bin/cycletime"
echo 9.9.9 >"$plugin/release/version"
echo '{"protocolVersion":"2025-06-18","capabilities":{"tools":{}},"serverInfo":{"name":"recorded","version":"9.9.9"}}' >"$plugin/mcp/initialize.json"
echo '{"tools":[{"name":"recorded_tool"}]}' >"$plugin/mcp/tools_list.json"

cat >"$work/program" <<'P'
#!/bin/sh
if [ "$1" = locale ]; then echo "${LC_ALL:-} ${LC_CTYPE:-}"; exit; fi
if [ "$1" != mcp ]; then echo "program $* in $(pwd)"; exit 7; fi
while IFS= read -r line; do
    case $line in
        *'"initialize"'*) echo '{"jsonrpc":"2.0","id":0,"result":{"protocolVersion":"2025-06-18","serverInfo":{"name":"real"}}}' ;;
        *notifications/*) ;;
        *) printf 'real got %s\n' "$line" ;;
    esac
done
P
gzip -c "$work/program" >"$work/release/$asset"
echo "$(sha <"$work/release/$asset")  $asset" >"$plugin/release/checksums.txt"

# A curl that takes as long as the test wants, and counts its calls
cat >"$work/bin/curl" <<P
#!/bin/sh
echo call >>"$work/calls"
sleep "\${SLOW:-0}"
exec $(command -v curl) "\$@"
P
chmod +x "$work/bin/curl"

export PATH="$work/bin:$PATH" CYCLETIME_DOWNLOAD_BASE="file://$work/release"
unset CYCLETIME_BINARY JAVA_HOME
launch() { "$plugin/bin/cycletime" "$@"; }
# To set a variable for one launch use env: some shells do not export "NAME=value function"
fresh() { CYCLETIME_HOME=$work/home.$1; export CYCLETIME_HOME; rm -rf "$CYCLETIME_HOME"; : >"$work/calls"; }

init='{"jsonrpc":"2.0","id":0,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}'
initialized='{"jsonrpc":"2.0","method":"notifications/initialized"}'
list='{"jsonrpc":"2.0","id":1,"method":"tools/list"}'
call='{"method":"tools/call","params":{"name":"x","arguments":{"id":"not-me","t":"a \"q\" \\ b"}},"jsonrpc":"2.0","id":2}'

fresh first
out=$(cd / && launch version --flag 2>"$work/err"); code=$?
check "first run fetches, then runs the program in the same folder" "$out" "program version --flag in /"
check "exit code of the program is kept" "$code" 7
contains "progress goes to stderr" "$(cat "$work/err")" "downloading CycleTime 9.9.9"
check "nothing is left behind" "$(leftovers "$CYCLETIME_HOME")" ""
out=$(launch version 2>&1 >/dev/null)
check "second run is silent and does not fetch" "$out$(wc -l <"$work/calls" | tr -d ' ')" 1
check "without a locale the program can spell any folder" "$(unset LC_ALL LC_CTYPE; env LANG='' "$plugin/bin/cycletime" locale)" " C.UTF-8"
check "the C locale does not hide that" "$(env LC_ALL=C LC_CTYPE=C "$plugin/bin/cycletime" locale)" "C.UTF-8 C.UTF-8"
check "a UTF-8 locale is left alone" "$(unset LC_CTYPE; env LC_ALL=de_DE.utf8 "$plugin/bin/cycletime" locale)" "de_DE.utf8 "
mode=$(ls -ld "$CYCLETIME_HOME" | cut -c1-10)
check "the data folder is private" "$mode" "drwx------"

contains "the program also has a fixed path for the terminal" "$("$CYCLETIME_HOME/bin/cycletime" x)" "program x"

fresh linked
ln -s "$plugin/bin/cycletime" "$work/bin/ct-link"
contains "works through a symlink" "$(ct-link x 2>/dev/null)" "program x"

fresh parallel
for i in 1 2 3 4 5; do env SLOW=2 "$plugin/bin/cycletime" "n$i" >"$work/out.$i" 2>/dev/null & done
wait
check "five sessions at once all work" "$(cat "$work"/out.* | grep -c '^program n')" 5
check "and fetch only once" "$(wc -l <"$work/calls" | tr -d ' ')" 1

fresh stale
mkdir -p "$CYCLETIME_HOME/bin/9.9.9/.lock"
(exit 0) & dead=$!; wait $dead
echo $dead >"$CYCLETIME_HOME/bin/9.9.9/.lock/pid"
contains "a lock left by a killed session is taken over" "$(launch x 2>/dev/null)" "program x"

fresh tampered
cp "$plugin/release/checksums.txt" "$work/good"
echo "0000000000000000000000000000000000000000000000000000000000000000  $asset" >"$plugin/release/checksums.txt"
out=$(launch x 2>&1); code=$?
check "a wrong checksum fails" "$code" 1
contains "and says so" "$out" "does not match its checksum"
check "and nothing is kept" "$(find "$CYCLETIME_HOME" -type f)" ""
: >"$plugin/release/checksums.txt"
contains "no release for this machine is explained" "$(launch x 2>&1)" "has been released for"
contains "also to the person, when a session starts" "$(launch context 2>&1)" \
    '{"systemMessage":"CycleTime cannot start: no CycleTime 9.9.9 program has been released for '
cp "$work/good" "$plugin/release/checksums.txt"

fresh offline
out=$(env CYCLETIME_DOWNLOAD_BASE="file://$work/nowhere" "$plugin/bin/cycletime" x 2>&1); code=$?
check "offline fails" "$code" 1
contains "and says what to do" "$out" "check the network connection"

fresh binary
contains "CYCLETIME_BINARY wins" "$(CYCLETIME_BINARY=$work/program; chmod +x "$work/program"; export CYCLETIME_BINARY; launch y)" "program y"
check "without any fetch" "$(cat "$work/calls")" ""
contains "a bad CYCLETIME_BINARY is reported" "$(env CYCLETIME_BINARY=/nope "$plugin/bin/cycletime" y 2>&1)" "/nope"

fresh context
check "the session start hook is silent before the program is there" "$(launch context 2>&1; echo $?)" 0
check "and does not fetch" "$(cat "$work/calls")" ""

fresh mcp
SLOW=3; export SLOW
{ printf '%s\n' '{"jsonrpc":"2.0","id":"p","method":"server/discover"}' "$init" "$initialized" "$list"; sleep 1; echo mark >"$work/mark"
  printf '%s\n' "$call"; sleep 4; printf '%s\n' '{"jsonrpc":"2.0","id":3,"method":"later"}'; } |
    launch mcp 2>/dev/null >"$work/mcp.out" &
sleep 1
early=$(cat "$work/mcp.out")
wait $!
contains "mcp answers a probe at once" "$early" '"id":"p","error":{"code":-32601'
contains "mcp answers initialize while fetching" "$early" '"id":0,"result":{"protocolVersion":"2025-06-18"'
contains "mcp answers tools/list while fetching" "$early" '"id":1,"result":{"tools":[{"name":"recorded_tool"}]}'
late=$(tail -n +4 "$work/mcp.out")
check "held calls and later ones reach the program, unchanged and in order, without a second handshake" "$late" \
    "real got $call
real got {\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"later\"}"
check "one fetch" "$(wc -l <"$work/calls" | tr -d ' ')" 1
SLOW=0

fresh mcpfail
out=$(printf '%s\n' "$init" "$initialized" "$call" | env CYCLETIME_DOWNLOAD_BASE="file://$work/nowhere" "$plugin/bin/cycletime" mcp 2>/dev/null | tail -n 1)
contains "a call that cannot be served is an error" "$out" '"id":2,"result":{"isError":true'
contains "with the reason" "$out" "could not download"

fresh mcpshort
printf '%s\n' "$init" | env SLOW=2 "$plugin/bin/cycletime" mcp >/dev/null 2>&1
sleep 4
[ -x "$CYCLETIME_HOME/bin/9.9.9/cycletime" ] && ok "the fetch outlives a short session" || not_ok "the fetch outlives a short session"
check "installed program passes straight through" "$(printf '%s\n' "$call" | launch mcp 2>&1)" "real got $call"

# Where only the jar is released, with a stand-in Java of a chosen version
fresh jar
HOME=$work/nobody
export HOME JAVA_VERSION_NOW=21.0.2
cat >"$work/bin/java" <<'P'
#!/bin/sh
if [ "$1" = -version ]; then echo "openjdk version \"$JAVA_VERSION_NOW\" 2024-01-16" >&2; exit; fi
shift 2
echo "java $*"
P
chmod +x "$work/bin/java"
echo jar >"$work/release/cycletime-9.9.9.jar"
echo "$(sha <"$work/release/cycletime-9.9.9.jar")  cycletime-9.9.9.jar" >"$plugin/release/checksums.txt"
check "falls back to Java where there is no native program" "$(launch hello 2>/dev/null)" "java hello"
# A Mac may have a newer Java in places this test cannot hide
if [ "$(uname -s)" != Darwin ]; then
    JAVA_VERSION_NOW=17.0.9
    out=$(launch hello 2>&1); code=$?
    check "a Java that is too old fails" "$code" 1
    contains "and says what is needed" "$out" "needs Java 21 or newer"
    contains "also to the person, when a session starts" "$(launch context)" '{"systemMessage":"CycleTime cannot start: this version of CycleTime needs Java 21'
    out=$(printf '%s\n' "$init" "$initialized" "$call" | launch mcp 2>/dev/null | tail -n 1)
    contains "and to Claude, when it uses a tool" "$out" "needs Java 21 or newer"
fi

echo
[ $failures = 0 ] && echo "All launcher tests passed ($shell)" || { echo "$failures failed ($shell)"; exit 1; }
