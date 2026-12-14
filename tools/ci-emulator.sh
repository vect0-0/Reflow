#!/usr/bin/env bash
# GitHub-hosted Linux runner only. Never address a connected phone or a pre-existing AVD.
set -euo pipefail
[[ "$GITHUB_ACTIONS" == true && "$1" =~ ^(26|36)$ && ! -e "$HOME/.android/avd/reflow-ci.ini" ]]
api=$1
serial=emulator-5564
image="system-images;android-$api;google_apis;x86_64"
sdkmanager "$image" platform-tools emulator
sudo setfacl -m "u:$USER:rw" /dev/kvm
avdmanager create avd -n reflow-ci -k "$image" -d pixel_5 <<<no
mkdir -p evidence
printf '%s\n' "$image" > evidence/image.txt
"$ANDROID_HOME/emulator/emulator" -avd reflow-ci -port 5564 -no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader_indirect > evidence/boot.txt 2>&1 &
pid=$!
trap 'kill "$pid" || true' EXIT
timeout 180 adb -s "$serial" wait-for-device
for i in {1..120}; do
  if [[ $(adb -s "$serial" shell getprop sys.boot_completed) == 1 ]]; then break; fi
  sleep 2
done
[[ $(adb -s "$serial" shell getprop sys.boot_completed) == 1 ]]
[[ $(adb -s "$serial" shell getprop ro.build.version.sdk) == "$api" ]]
adb -s "$serial" shell input keyevent KEYCODE_WAKEUP
adb -s "$serial" shell wm dismiss-keyguard
adb -s "$serial" shell svc power stayon true
adb -s "$serial" shell settings put secure immersive_mode_confirmations confirmed
for key in window_animation_scale transition_animation_scale animator_duration_scale; do
  adb -s "$serial" shell settings put global "$key" 0
done
(cd apks && sha256sum -c SHA256SUMS)
cp apks/SHA256SUMS evidence/
if [[ "$FULL" == true ]]; then
  python3 -IB tools/pdf-stage-upgrade.py "$serial" apks/v8.apk apks apks/app-debug-androidTest.apk evidence/upgrade
  # Only this ephemeral CI process created the emulator and installed these synthetic rows.
  adb -s "$serial" shell pm clear cn.yuegou.app | grep -x Success
fi
python3 -IB tools/pdf-stage-device.py "$serial" apks evidence/basic
if [[ "$FULL" == true ]]; then
  python3 -IB tools/pdf-stage-roundtrip.py "$serial" apks evidence/roundtrip --defer-pdfkit
  adb -s "$serial" shell settings put system font_scale 2.0
  adb -s "$serial" shell wm size 880x1760
  adb -s "$serial" shell wm density 440
  adb -s "$serial" shell am start -S -W -n cn.yuegou.app/.MainActivity
  sleep 4
  adb -s "$serial" shell uiautomator dump /sdcard/layout.xml
  adb -s "$serial" exec-out screencap -p > evidence/large.png
  for label in 书架 分类 笔记; do
    adb -s "$serial" exec-out cat /sdcard/layout.xml | grep -F "$label" > /dev/null
  done
fi
