#!/usr/bin/env bash
set -euo pipefail

adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
result="$(adb shell am instrument -w -r io.github.topgun1111.niceprint.debug.test/io.github.topgun1111.niceprint.WorkspaceSmoke)"
printf '%s\n' "$result"
grep -q 'NICEPRINT_SMOKE_OK' <<< "$result"
