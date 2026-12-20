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

A11Y_DUMP="$(adb shell dumpsys accessibility || true)"
if ! printf '%s\n' "$A11Y_DUMP" | grep -E "${PKG}/(\\.|${PKG}\\.)TouchpadService" >/dev/null; then
  echo "::error::TouchpadService component not listed in dumpsys accessibility under R8 Release APK"
  exit 1
fi

OVERLAY_COUNT="$(adb shell dumpsys window windows | grep -c "ty=ACCESSIBILITY_OVERLAY" || true)"
if [ "${OVERLAY_COUNT:-0}" -lt 2 ]; then
  echo "::error::Expected at least 2 ACCESSIBILITY_OVERLAY windows (panel + cursor), found ${OVERLAY_COUNT:-0}"
  exit 1
fi
echo "==> Verified TouchpadService bound in dumpsys accessibility with ${OVERLAY_COUNT} ACCESSIBILITY_OVERLAY windows"

echo "==> Exercising real touch interactions on R8 Release APK overlays and MainActivity"
adb shell input swipe 540 1600 680 1480 180
sleep 1
adb shell input tap 540 1550
sleep 1
adb shell input swipe 540 1500 540 900 200
sleep 1

echo "==> Exercising live multi-orientation rotation with R8 Release APK + TouchpadService active"
adb shell settings put system accelerometer_rotation 0
adb shell settings put system user_rotation 1
sleep 2
adb shell settings put system user_rotation 3
sleep 2
adb shell settings put system user_rotation 0
sleep 2

OVERLAY_AFTER_ROT="$(adb shell dumpsys window windows | grep -c "ty=ACCESSIBILITY_OVERLAY" || true)"
if [ "${OVERLAY_AFTER_ROT:-0}" -lt 2 ]; then
  echo "::error::Expected overlays to recover after multi-rotation, found ${OVERLAY_AFTER_ROT:-0}"
  exit 1
fi

echo "==> Exercising background/home + MainActivity relaunch while TouchpadService is active"
adb shell input keyevent KEYCODE_HOME
sleep 1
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

TRIAL_APK="$(dirname "$APK_PATH")/OpenTouchpad-live.apk"
if [ -f "$TRIAL_APK" ]; then
  echo "==> Installing the signed trial alongside the regular release"
  TRIAL="$PKG.trial"
  adb install "$TRIAL_APK"
  adb shell pm path "$PKG" | grep -F 'package:'
  adb shell pm path "$TRIAL" | grep -F 'package:'
  adb shell am start -W -n "$TRIAL/$PKG.MainActivity" | grep -F 'Status: ok'
  adb shell settings put secure enabled_accessibility_services "$TRIAL/$PKG.TouchpadService"
  adb shell settings put secure accessibility_enabled 1
  for _ in $(seq 1 30); do
    adb shell dumpsys window windows > "$LOG_DIR/trial-windows.txt"
    if grep -F -A 18 "$TRIAL" "$LOG_DIR/trial-windows.txt" | grep 'ty=ACCESSIBILITY_OVERLAY' >/dev/null; then
      echo "==> Signed trial service attached its overlay"
      exit 0
    fi
    sleep 1
  done
  echo "::error::No signed trial overlay"
  exit 1
fi
