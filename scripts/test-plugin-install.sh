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
work=$HOME/projet-é
mkdir -p "$work" "$HOME/projet-è"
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

if [ "$(uname -s)" = Darwin ]; then
    # macOS refuses to run unsigned programs that carry this mark; browsers set it, git and curl do not
    marked=$(xattr -lr "$HOME/.claude" "$HOME/.cycletime/bin" 2>/dev/null | grep com.apple.quarantine || true)
    [ -z "$marked" ] || die "marked as downloaded from the internet: $marked"
fi

step "the session start hook"
expect "$("$launcher" context)" "Install check"
if [ "$(uname -s)" = Darwin ]; then
    # é as one character and as e with an accent: two spellings of one folder
    for spelling in '\303\251' 'e\314\201'; do
        same=$HOME/$(printf "projet-$spelling")
        cd "$same"
        expect "$("$launcher" context)" "Install check"
        expect "$(cd / && CLAUDE_PROJECT_DIR=$same "$launcher" context)" "Install check"
    done
fi
for other in / "$HOME/projet-è"; do
    cd "$other"
    [ -z "$("$launcher" context 2>&1)" ] || die "the hook must be silent in $other, a folder without a project"
done
cd "$work"

step "the command for the terminal"
expect "$("$HOME/.cycletime/bin/cycletime" status)" "is running"

step "version $("$launcher" version)"
start=$(date +%s)
"$launcher" stop
"$launcher" mcp </dev/null >/dev/null
echo "cold start and stop: $(($(date +%s) - start)) s"

step "uninstall as the README says, which keeps the data"
~/.cycletime/bin/cycletime stop
claude plugin uninstall cycletime@spiralhouse
claude plugin marketplace remove spiralhouse
rm -rf ~/.cycletime/bin
[ -s ~/.cycletime/data/cycletime.mv.db ] || die "the data is gone"
claude plugin install cycletime --marketplace "$marketplace"
expect "$(session project_list_projects '{}')" "Install check"
echo "All install checks passed"
