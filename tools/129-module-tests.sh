#!/bin/bash
# Run the library instrumentation suites against one explicitly named emulator only.
set -eu
cd "$(dirname "$0")/.."
serial=${1:?usage: bash tools/129-module-tests.sh emulator-NNNN}
[[ "$serial" =~ ^emulator-[0-9]+$ ]] || { printf 'Only emulator serials accepted\n' >&2; exit 2; }
adb="${ANDROID_HOME:-$HOME/Library/Android/sdk}/platform-tools/adb"
api=$("$adb" -s "$serial" shell getprop ro.build.version.sdk | tr -d '\r')
base="${REFLOW_TEST_REPORT_DIR:-build/reports/device-tests}/api${api}"
mkdir -p "$base"
rc=0
for module in storage engine; do
  pkg="cn.yuegou.$module.test"
  apk="$module/build/outputs/apk/androidTest/debug/$module-debug-androidTest.apk"
  "$adb" -s "$serial" install -r -t "$apk"
  "$adb" -s "$serial" shell am instrument -w "$pkg/androidx.test.runner.AndroidJUnitRunner" > "$base/$module-tests.txt"
  grep -E 'OK \([0-9]+ tests?\)' "$base/$module-tests.txt" || { printf '%s failed; see %s/%s-tests.txt\n' "$module" "$base" "$module"; rc=1; }
done
exit "$rc"
