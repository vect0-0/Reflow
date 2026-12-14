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
apks=$(mktemp -d)
trap 'rm -rf "$apks"' EXIT
for module in storage engine; do
  apk="$module/build/outputs/apk/androidTest/debug/$module-debug-androidTest.apk"
  ln -s "$PWD/$apk" "$apks/"
done
python3 -IB tools/pdf-stage-device.py "$serial" "$apks" "$base/run-$(date +%s)-$$" --libraries
