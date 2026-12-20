#!/usr/bin/env bash
set -Eeuo pipefail

# Save a small, bounded diagnostic bundle if the emulator preflight or tests fail.
DIAG_DIR="source/ASGARD/build/api32-emulator-diagnostics"
mkdir -p "$DIAG_DIR"

capture_failure_diagnostics() {
  local exit_status="$?"
  trap - ERR
  mkdir -p "$DIAG_DIR"
  {
    echo "captured_at_utc=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    echo "original_exit_status=$exit_status"
    echo "expected_api_level=32"
  } > "$DIAG_DIR/failure-host-state.txt"
  adb devices -l > "$DIAG_DIR/failure-adb-devices.txt" 2>&1 || true
  adb logcat -d -t 8000 -v threadtime > "$DIAG_DIR/failure-logcat.txt" 2>&1 || true
  exit "$exit_status"
}
trap capture_failure_diagnostics ERR

echo "Waiting for Android 12L emulator..."
timeout --foreground --signal=TERM --kill-after=3s 120s adb wait-for-device
ACTUAL_API_LEVEL="$(adb shell getprop ro.build.version.sdk | tr -d '\r')"
if [[ "$ACTUAL_API_LEVEL" != "32" ]]; then
  echo "Expected Android API 32 emulator, but runtime reports API $ACTUAL_API_LEVEL." >&2
  exit 2
fi
echo "Confirmed Android runtime API level: $ACTUAL_API_LEVEL"

adb shell input keyevent KEYCODE_WAKEUP || true
adb shell wm dismiss-keyguard || true

# Keep compound shell syntax in this checked-in Bash file rather than embedding
# a multiline block in the emulator action's single-command script input.
cd source
./gradlew --no-daemon :app:connectedDebugAndroidTest
