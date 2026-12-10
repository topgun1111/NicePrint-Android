#!/usr/bin/env bash
set -euo pipefail

python3 scripts/pcprint-smoke.py &
fixture=$!
trap 'kill "$fixture" 2>/dev/null || true' EXIT
for attempt in {1..20}; do
    if curl -fsS http://127.0.0.1:8799/ping >/dev/null 2>&1; then break; fi
    sleep 0.25
done
curl -fsS http://127.0.0.1:8799/ping >/dev/null
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
result="$(adb shell am instrument -w -r io.github.topgun1111.niceprint.debug.test/io.github.topgun1111.niceprint.WorkspaceSmoke)"
printf '%s\n' "$result"
grep -q 'NICEPRINT_SMOKE_OK' <<< "$result"
