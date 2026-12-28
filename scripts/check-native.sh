#!/bin/sh
# Says in a minute or two whether all code compiles natively, without making a program. The jar and the unit
# tests cannot show this. Run it before a native build is started anywhere else.
#
#   GRAALVM_HOME=... scripts/check-native.sh        (GRADLE names another Gradle command)
set -u
: "${GRAALVM_HOME:?set GRAALVM_HOME to a GraalVM 25}"
cd "$(dirname "$0")/.." || exit
log=$(mktemp)
trap 'rm -f "$log"' EXIT
${GRADLE:-./gradlew} nativeCompile --rerun -PnativeCheck -PnativeQuick --no-configuration-cache >"$log" 2>&1
# Judge by the analysis itself: Gradle may also complain that no program came out
if grep -q 'Performing analysis.*\*' "$log" && ! grep -q 'Fatal error' "$log"; then
    echo "All code compiles natively."
else
    grep -E '^Fatal error|^Caused by|^Error|^e: |Parser context' "$log" || tail -40 "$log"
    echo "This does not compile natively." >&2
    exit 1
fi
