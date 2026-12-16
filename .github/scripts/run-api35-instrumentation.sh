#!/usr/bin/env bash
set -Eeuo pipefail

DIAG_DIR="source/ASGARD/build/reports/androidTests/connected/debug/device-diagnostics"
mkdir -p "$DIAG_DIR"

capture_diagnostics() {
  local exit_status="${1:-1}"
  echo "Collecting API 35 emulator diagnostics (exit=$exit_status)." >&2

  adb shell settings get secure show_ime_with_hard_keyboard > "$DIAG_DIR/show_ime_with_hard_keyboard.txt" 2>&1 || true
  adb shell settings get secure default_input_method > "$DIAG_DIR/default_input_method.txt" 2>&1 || true
  adb shell ime list -s > "$DIAG_DIR/available-input-methods.txt" 2>&1 || true
  adb shell dumpsys window windows > "$DIAG_DIR/window-windows.txt" 2>&1 || true
  adb shell dumpsys input_method > "$DIAG_DIR/input-method.txt" 2>&1 || true
  adb shell dumpsys activity activities > "$DIAG_DIR/activity-activities.txt" 2>&1 || true
  adb logcat -d -t 12000 -v threadtime > "$DIAG_DIR/logcat.txt" 2>&1 || true

  return 0
}

on_preflight_error() {
  local exit_status="$?"
  trap - ERR
  capture_diagnostics "$exit_status"
  exit "$exit_status"
}
trap on_preflight_error ERR

echo "Waiting for API 35 emulator..."
adb wait-for-device
adb shell input keyevent KEYCODE_WAKEUP || true
adb shell wm dismiss-keyguard || true
adb shell settings put secure show_ime_with_hard_keyboard 1

# Select Gboard when it is present. Keep this in this Bash script (rather than
# a multiline action input) so command state and compound shell syntax persist.
AVAILABLE_IMES="$(adb shell ime list -s | tr -d '\r')"
GBOARD_ID="$(printf '%s\n' "$AVAILABLE_IMES" | grep -m1 '^com.google.android.inputmethod.latin/' || true)"
if [[ -n "$GBOARD_ID" ]]; then
  adb shell ime set "$GBOARD_ID"
fi
sleep 2

echo "=== API 35 emulator input preflight ==="
echo "show_ime_with_hard_keyboard=$(adb shell settings get secure show_ime_with_hard_keyboard | tr -d '\r')"
echo "default_input_method=$(adb shell settings get secure default_input_method | tr -d '\r')"
echo "available_input_methods:"
printf '%s\n' "$AVAILABLE_IMES"
echo "input_method_state:"
adb shell dumpsys input_method | grep -E 'mCurMethodId|mInputShown|mShowRequested|mInteractive' | head -n 20 || true
echo "window_focus_state:"
adb shell dumpsys window | grep -E 'mCurrentFocus|mFocusedApp' | head -n 10 || true

# From here on, Gradle owns the instrumentation test status. Preserve its
# exact exit code and capture AVD state only when the test task fails.
trap - ERR
adb logcat -c || true

if (cd source && ./gradlew --no-daemon :app:connectedDebugAndroidTest); then
  echo "API 35 instrumentation tests completed successfully."
else
  test_status="$?"
  echo "API 35 instrumentation tests failed; collecting emulator diagnostics." >&2
  capture_diagnostics "$test_status"
  exit "$test_status"
fi
