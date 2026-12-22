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
  adb shell dumpsys meminfo "$PKG" > "${LOG_DIR}/meminfo.txt" 2>&1 || true
  adb shell dumpsys power > "${LOG_DIR}/power.txt" 2>&1 || true
  adb shell dumpsys alarm > "${LOG_DIR}/alarm.txt" 2>&1 || true
  adb shell dumpsys jobscheduler > "${LOG_DIR}/jobscheduler.txt" 2>&1 || true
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

echo "==> Auditing R8 Release APK power & performance proxy invariants"
adb shell dumpsys window windows | tr -d '\r' > "${LOG_DIR}/windows_audit.txt"
python3 - "$PKG" "${LOG_DIR}/windows_audit.txt" <<'PY'
import pathlib, sys
pkg, path = sys.argv[1], sys.argv[2]
text = pathlib.Path(path).read_text(encoding="utf-8", errors="replace")
blocks = []
cur = []
for line in text.splitlines():
    if line.lstrip().startswith("Window #"):
        if cur:
            blocks.append("\n".join(cur))
        cur = [line]
    elif cur:
        cur.append(line)
if cur:
    blocks.append("\n".join(cur))

a11y = [b for b in blocks if pkg in b and "ty=ACCESSIBILITY_OVERLAY" in b]
if len(a11y) < 2:
    sys.exit(f"Expected >= 2 ACCESSIBILITY_OVERLAY windows for {pkg}, found {len(a11y)}")
missing_hw = [b.splitlines()[0].strip() for b in a11y if "HARDWARE_ACCELERATED" not in b]
if missing_hw:
    sys.exit(f"ACCESSIBILITY_OVERLAY windows missing HARDWARE_ACCELERATED under R8 APK: {missing_hw}")
print(f"==> Verified all {len(a11y)} ACCESSIBILITY_OVERLAY windows carry HARDWARE_ACCELERATED")
PY

APP_UID="$(adb shell dumpsys package "$PKG" | grep -m1 -oE '(userId|appId)=[0-9]+' | cut -d= -f2 | tr -d '\r' || true)"
adb shell dumpsys power | tr -d '\r' > "${LOG_DIR}/power_audit.txt"
python3 - "$PKG" "${APP_UID:-}" "${LOG_DIR}/power_audit.txt" <<'PY'
import pathlib, sys
pkg, uid, path = sys.argv[1], sys.argv[2], sys.argv[3]
in_wl = False
bad = []
for line in pathlib.Path(path).read_text(encoding="utf-8", errors="replace").splitlines():
    t = line.strip()
    if t.startswith("Wake Locks:"):
        in_wl = True
        continue
    if not in_wl:
        continue
    if not t or not line.startswith("  "):
        in_wl = False
        continue
    if pkg in line or (uid and (f"uid={uid} " in line or f"uid={uid})" in line)):
        bad.append(t)
if bad:
    sys.exit(f"Active WakeLocks held by {pkg} (uid={uid}): {bad}")
print(f"==> Verified 0 active WakeLocks for {pkg}")
PY

adb shell dumpsys alarm | tr -d '\r' > "${LOG_DIR}/alarm_audit.txt"
python3 - "$PKG" "${LOG_DIR}/alarm_audit.txt" <<'PY'
import pathlib, sys
pkg, path = sys.argv[1], sys.argv[2]
bad = []
for line in pathlib.Path(path).read_text(encoding="utf-8", errors="replace").splitlines():
    t = line.strip()
    if t.startswith(("Broadcast ref count:", "Past Alarms:", "Alarm Stats:", "Recent Wakeups", "App Standby")):
        break
    if pkg in t and any(tok in t for tok in ("Alarm{", "PendingIntent{", "ELAPSED", "RTC")):
        bad.append(t)
if bad:
    sys.exit(f"Pending alarms scheduled by {pkg}: {bad}")
print(f"==> Verified 0 pending alarms for {pkg}")
PY

adb shell dumpsys jobscheduler | tr -d '\r' > "${LOG_DIR}/jobscheduler_audit.txt"
python3 - "$PKG" "${LOG_DIR}/jobscheduler_audit.txt" <<'PY'
import pathlib, sys
pkg, path = sys.argv[1], sys.argv[2]
bad = []
for line in pathlib.Path(path).read_text(encoding="utf-8", errors="replace").splitlines():
    t = line.strip()
    if t.startswith(("Job history:", "Recent ", "Historical ")):
        break
    if pkg in t and ("JOB #" in t or "JobInfo" in t):
        bad.append(t)
if bad:
    sys.exit(f"Scheduled jobs found for {pkg}: {bad}")
print(f"==> Verified 0 scheduled jobs for {pkg}")
PY

# Return to Home so only TouchpadService overlays stay idle on screen, then sample idle CPU & PSS.
adb shell input keyevent KEYCODE_HOME
sleep 1

read_cpu_ticks() {
  adb shell cat "/proc/${1}/stat" | tr -d '\r' | awk -F') ' '{print $2}' | awk '{print $12 + $13}'
}
CPU_BEFORE="$(read_cpu_ticks "$PID_AFTER")"
sleep 3
CPU_AFTER="$(read_cpu_ticks "$PID_AFTER")"
CPU_DELTA=$((CPU_AFTER - CPU_BEFORE))
echo "==> R8 Release APK 3s idle CPU delta: ${CPU_DELTA} ticks (before=${CPU_BEFORE}, after=${CPU_AFTER})"
if [ "$CPU_DELTA" -gt 35 ]; then
  echo "::error::R8 Release APK idle CPU delta ${CPU_DELTA} ticks over 3s exceeded budget (35 ticks)"
  exit 1
fi

MEMINFO_OUT="$(adb shell dumpsys meminfo "$PKG" | tr -d '\r')"
printf '%s\n' "$MEMINFO_OUT" > "${LOG_DIR}/meminfo_idle.txt"
TOTAL_PSS_KB="$(printf '%s\n' "$MEMINFO_OUT" | awk '/TOTAL PSS:/ {print $3; exit} /^[[:space:]]*TOTAL[[:space:]]+[0-9]+/ {print $2; exit}')"
echo "==> R8 Release APK idle TOTAL PSS: ${TOTAL_PSS_KB:-unknown} KB"
if [ -z "${TOTAL_PSS_KB:-}" ] || [ "$TOTAL_PSS_KB" -le 0 ] || [ "$TOTAL_PSS_KB" -gt 200000 ]; then
  echo "::error::R8 Release APK TOTAL PSS (${TOTAL_PSS_KB:-empty} KB) out of expected range (1..200000 KB)"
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
