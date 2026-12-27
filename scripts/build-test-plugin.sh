#!/bin/sh
# Builds the plugin for private testing on this machine: the program is inside, nothing is downloaded or published.
#
#   scripts/build-test-plugin.sh [--jar | --binary PATH] [OUT_DIR]     (default: build/test-plugin)
#
# Then:  claude plugin install cycletime --marketplace OUT_DIR
set -eu
repo=$(cd "$(dirname "$0")/.." && pwd)
kind=native binary=
while :; do
    case ${1:-} in
        --jar) kind=jar; shift ;;
        --binary) binary=$(cd "$(dirname "$2")" && pwd)/$(basename "$2"); shift 2 ;;
        -h | --help) sed -n '2,6s/^# \{0,1\}//p' "$0"; exit ;;
        *) break ;;
    esac
done
out=${1:-$repo/build/test-plugin}
case $out in /*) ;; *) out=$PWD/$out ;; esac
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

cd "$repo"
sum() { if command -v sha256sum >/dev/null; then sha256sum "$1"; else shasum -a 256 "$1"; fi | cut -c1-8; }
base=$(cat plugin/release/version)
if [ "$kind" = jar ]; then
    ${GRADLE:-./gradlew} --console=plain -q buildFatJar
    program=$repo/build/libs/cycletime-server.jar
    # Its own version, so that a changed test build is never mistaken for one already in ~/.cycletime
    version=$base-test.$(sum "$program")
    asset=$work/cycletime-$version.jar
    cp "$program" "$asset"
else
    if [ -z "$binary" ]; then
        : "${GRAALVM_HOME:?set GRAALVM_HOME to a GraalVM 21, or use --jar}"
        ${GRADLE:-./gradlew} --console=plain -q nativeCompile
        binary=$repo/build/native/nativeCompile/cycletime
    fi
    program=$binary
    case $(uname -s) in Darwin) os=macos ;; *) os=linux ;; esac
    case $(uname -m) in arm64 | aarch64) arch=arm64 ;; *) arch=x64 ;; esac
    version=$base-test.$(sum "$program")
    asset=$work/cycletime-$version-$os-$arch.gz
    gzip -9 -n -c "$program" >"$asset"
fi

rm -rf "$out" "$out.tar.gz"
mkdir -p "$(dirname "$out")"
python3 scripts/assemble_plugin.py --version "$version" --out "$out" --bundle --program "$program" "$asset"
tar -czf "$out.tar.gz" -C "$(dirname "$out")" "$(basename "$out")"
echo
echo "CycleTime $version is ready to test:"
echo "  claude plugin install cycletime --marketplace $out"
echo "On another machine of the same kind, unpack $out.tar.gz first."
