#!/usr/bin/env bash
set -euo pipefail

APK_PATH="${1:?Usage: ci_release_apk_smoke.sh <apk-path> [log-dir]}"
LOG_DIR="${2:-/tmp/release-smoke-logs}"
PKG="io.github.opentouchpad"
SERVICE="${PKG}/${PKG}.TouchpadService"

mkdir -p "$LOG_DIR"

dump_diagnostics() {
  adb logcat -d -b crash > "${LOG_DIR}/crash.txt" 2>&1 || true
  adb logcat -d -t 500 > "${LOG_DIR}/logcat.txt" 2>&1 || true
  adb shell dumpsys accessibility > "${LOG_DIR}/accessibility.txt" 2>&1 || true
  adb shell dumpsys window windows > "${LOG_DIR}/windows.txt" 2>&1 || true
}

cleanup() {
  local status=$?
  dump_diagnostics
  adb shell settings put secure accessibility_enabled 0 >/dev/null 2>&1 || true
  adb shell settings delete secure enabled_accessibility_services >/dev/null 2>&1 || true
  adb shell settings put system user_rotation 0 >/dev/null 2>&1 || true
  adb shell settings put system accelerometer_rotation 1 >/dev/null 2>&1 || true
  exit "$status"
}
trap cleanup EXIT

echo "==> Waiting for emulator boot"
adb wait-for-device
for _ in $(seq 1 60); do
  if [ "$(adb shell getprop sys.boot_completed | tr -d '\r')" = "1" ]; then
    break
  fi
  sleep 1
done

adb logcat -c
echo "==> Installing R8 Release APK: $APK_PATH"
adb install -r "$APK_PATH"

echo "==> Launching MainActivity"
LAUNCH_OUT="$(adb shell am start -W -n "${PKG}/.MainActivity")"
echo "$LAUNCH_OUT"
printf '%s\n' "$LAUNCH_OUT" | grep "Status: ok" >/dev/null

sleep 2
PID_INITIAL="$(adb shell pidof "$PKG" | tr -d '\r' | awk '{print $1}')"
if [ -z "$PID_INITIAL" ]; then
  echo "::error::MainActivity failed to stay running after launch"
  exit 1
fi
echo "==> App process alive: PID=$PID_INITIAL"

echo "==> Enabling TouchpadService accessibility service"
adb shell settings put secure enabled_accessibility_services "$SERVICE"
adb shell settings put secure accessibility_enabled 1

BOUND=0
for _ in $(seq 1 25); do
  WIN_DUMP="$(adb shell dumpsys window windows || true)"
  if printf '%s\n' "$WIN_DUMP" | grep -A 15 "io.github.opentouchpad" | grep "ACCESSIBILITY_OVERLAY" >/dev/null; then
    BOUND=1
    break
  fi
  sleep 1
done

if [ "$BOUND" -ne 1 ]; then
  echo "::error::TouchpadService did not bind or mount ACCESSIBILITY_OVERLAY within timeout"
  exit 1
fi
echo "==> TouchpadService bound and ACCESSIBILITY_OVERLAY mounted"

echo "==> Exercising live rotation with R8 Release APK + TouchpadService active"
adb shell settings put system accelerometer_rotation 0
adb shell settings put system user_rotation 1
sleep 2
adb shell settings put system user_rotation 0
sleep 2

echo "==> Re-launching MainActivity while TouchpadService is active"
RELAUNCH_OUT="$(adb shell am start -W -n "${PKG}/.MainActivity")"
printf '%s\n' "$RELAUNCH_OUT" | grep "Status: ok" >/dev/null
sleep 1

PID_AFTER="$(adb shell pidof "$PKG" | tr -d '\r' | awk '{print $1}')"
if [ -z "$PID_AFTER" ] || [ "$PID_AFTER" != "$PID_INITIAL" ]; then
  echo "::error::App process crashed or restarted during smoke test (before=$PID_INITIAL after=$PID_AFTER)"
  exit 1
fi

CRASH_LOG="$(adb logcat -d -b crash || true)"
if printf '%s\n' "$CRASH_LOG" | grep -E "FATAL EXCEPTION|Process: ${PKG}" >/dev/null; then
  echo "::error::Crash detected in logcat -b crash:"
  echo "$CRASH_LOG"
  exit 1
fi

echo "==> Disabling TouchpadService and verifying clean teardown"
adb shell settings put secure accessibility_enabled 0
adb shell settings delete secure enabled_accessibility_services
sleep 2

CRASH_LOG_AFTER="$(adb logcat -d -b crash || true)"
if printf '%s\n' "$CRASH_LOG_AFTER" | grep -E "FATAL EXCEPTION|Process: ${PKG}" >/dev/null; then
  echo "::error::Crash detected during TouchpadService teardown:"
  echo "$CRASH_LOG_AFTER"
  exit 1
fi

echo "==> Release APK R8 smoke test passed (PID=$PID_AFTER remained healthy throughout)"
