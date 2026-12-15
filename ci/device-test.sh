#!/usr/bin/env bash
# Runs inside the booted emulator: install, test, collect screenshots and the log.
set -u
adb shell mkdir -p /sdcard/shots
adb logcat -c
gradle :app:connectedDebugAndroidTest --no-daemon
status=$?
mkdir -p shots
adb pull /sdcard/shots/. shots/ >/dev/null 2>&1
echo "===== test results ====="
python3 ci/report.py
echo "===== errors in the device log ====="
adb logcat -d | grep -E "AndroidRuntime|FATAL|DeviceTest|TransformerInternal|ExportException|VideoFrameProcess" | head -150
exit $status
