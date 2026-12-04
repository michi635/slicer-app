#!/bin/bash
# Runs the UI test (AppTest) on the emulator twice: phone screen, then tablet screen. Results in $1/<layout>/.
set -u
OUT=$1
APP=android/app/build/outputs/apk/debug/app-debug.apk
TEST=android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb root >/dev/null 2>&1; sleep 3
adb install -r -g "$APP" && adb install -r -g "$TEST" || exit 1
adb shell settings put global window_animation_scale 0
adb shell settings put global transition_animation_scale 0
adb shell settings put global animator_duration_scale 0
# The emulator's own launcher sometimes stops responding under load; its dialog would block every tap
adb shell settings put global hide_error_dialogs 1
adb shell settings put global anr_show_background 0
# Its home screen starves under the slicing load and pops "Pixel Launcher isn't responding" over the app:
# the test needs no home screen
for l in com.google.android.apps.nexuslauncher com.android.launcher3; do adb shell pm disable-user --user 0 $l >/dev/null 2>&1; adb shell am force-stop $l >/dev/null 2>&1; done
status=0
for layout in phone tablet; do
  if [ "$layout" = tablet ]; then adb shell wm size 2560x1600; adb shell wm density 320; else adb shell wm size reset; adb shell wm density reset; fi
  # A fresh app for each run (settings of the previous run would carry over)
  adb shell pm clear com.michi635.slicer >/dev/null
  adb logcat -c
  sleep 3
  mkdir -p "$OUT/$layout"
  timeout 2400 adb shell am instrument -w -r -e layout "$layout" -e class com.michi635.slicer.AppTest \
    com.michi635.slicer.test/androidx.test.runner.AndroidJUnitRunner > "$OUT/$layout/instrument.txt" 2>&1
  adb pull "/sdcard/Android/data/com.michi635.slicer/files/uitest/$layout/." "$OUT/$layout/" >/dev/null 2>&1
  adb logcat -d -s AppTest:I slicercore:* AndroidRuntime:E DEBUG:* libc:* lowmemorykiller:* ActivityManager:I > "$OUT/$layout/logcat.txt" 2>&1
  adb logcat -d -b crash > "$OUT/$layout/crash.txt" 2>&1 || true
  echo "=============== $layout"
  cat "$OUT/$layout/report.txt" 2>/dev/null || tail -40 "$OUT/$layout/instrument.txt"
  grep -q "^OK (1 test)" "$OUT/$layout/instrument.txt" || { status=1; grep -E "INSTRUMENTATION_|Exception|Error" "$OUT/$layout/instrument.txt" | head -20; }
done
adb shell wm size reset; adb shell wm density reset
exit $status
