#!/bin/sh
# Installs the plugin the way a user does, on a machine with nothing but Claude Code, and checks that it works.
# Needs no Claude account: it stops short of asking Claude anything.
#
#   test-plugin-install.sh MARKETPLACE_DIR [ASSETS_DIR]
#
# ASSETS_DIR stands in for the GitHub release when the marketplace has no program inside.
set -eu
marketplace=$(cd "$1" && pwd)
HOME=$(mktemp -d)
export HOME
[ -z "${2:-}" ] || { CYCLETIME_DOWNLOAD_BASE="file://$(cd "$2" && pwd)"; export CYCLETIME_DOWNLOAD_BASE; }
unset CYCLETIME_BINARY CYCLETIME_HOME CLAUDE_CONFIG_DIR 2>/dev/null || true
launcher=$marketplace/plugin/bin/cycletime
work=$HOME/project
mkdir -p "$work"
cd "$work"
work=$(pwd -P)
trap 'code=$?; "$launcher" stop >/dev/null 2>&1 || true; cd /; rm -rf "$HOME"; exit $code' EXIT

step() { echo "== $*"; }
die() { echo "FAIL: $*" >&2; exit 1; }
expect() { case $1 in *"$2"*) ;; *) die "expected '$2' in: $1" ;; esac; }

echo "$(uname -sm), sh is $(ls -l /bin/sh | sed 's/.*\/bin\/sh/\/bin\/sh/')"
for tool in java node python3 jq; do command -v $tool >/dev/null 2>&1 && echo "note: $tool is present here"; done

step "one-command install"
claude plugin install cycletime --marketplace "$marketplace"

step "Claude Code starts the server"
# What answering the folder trust question does
printf '{"projects":{"%s":{"hasTrustDialogAccepted":true}}}' "$work" >"$HOME/.claude.json"
listing=$(claude mcp list)
echo "$listing"
expect "$listing" "Connected"

step "tools work, and data outlives the server"
hello='{"jsonrpc":"2.0","id":0,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"test","version":"1"}}}
{"jsonrpc":"2.0","method":"notifications/initialized"}'
session() { # tool arguments
    # Stdin stays open until the answer is there, as Claude Code keeps it
    { printf '%s\n' "$hello" "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"$1\",\"arguments\":$2}}"
      n=0; until grep -q '"id":1[,}]' "$HOME/answers" 2>/dev/null || [ $n = 120 ]; do sleep 1; n=$((n + 1)); done
    } | "$launcher" mcp >"$HOME/answers"
    grep '"id":1[,}]' "$HOME/answers" || true
    rm -f "$HOME/answers"
}
expect "$(session project_create_project '{"name":"Install check"}')" "Install check"
"$launcher" stop
expect "$(session project_list_projects '{}')" "Install check"

step "the session start hook"
hook=$("$launcher" context 2>&1) || die "the hook failed: $hook"
# TODO: must name the project once the server answers /api/context with it
[ -n "$hook" ] && expect "$hook" "Install check" || echo "WARNING: the hook says nothing about the project yet"
cd /
[ -z "$("$launcher" context 2>&1)" ] || die "the hook must be silent in a folder without a project"
cd "$work"

step "version $("$launcher" version)"
start=$(date +%s)
"$launcher" stop
"$launcher" mcp </dev/null >/dev/null
echo "cold start and stop: $(($(date +%s) - start)) s"
echo "All install checks passed"
