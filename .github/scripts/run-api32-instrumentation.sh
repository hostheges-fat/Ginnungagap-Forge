#!/usr/bin/env bash
set -Eeuo pipefail

# Keep diagnostics outside Gradle's connected-test report tree, which Gradle
# clears before instrumentation starts.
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
  adb shell dumpsys window windows > "$DIAG_DIR/failure-window-windows.txt" 2>&1 || true
  adb shell dumpsys input_method > "$DIAG_DIR/failure-input-method.txt" 2>&1 || true
  adb logcat -d -t 16000 -v threadtime > "$DIAG_DIR/failure-logcat.txt" 2>&1 || true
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

# Match the known-good API 37 input preflight: emulator hardware-keyboard mode
# must not suppress the software IME used by the real Composer lifecycle tests.
adb shell settings put secure show_ime_with_hard_keyboard 1
AVAILABLE_IMES="$(adb shell ime list -s | tr -d '\r')"
GBOARD_ID="$(printf '%s\n' "$AVAILABLE_IMES" | grep -m1 '^com.google.android.inputmethod.latin/' || true)"
LATIN_ID="$(printf '%s\n' "$AVAILABLE_IMES" | grep -m1 '^com.android.inputmethod.latin/' || true)"
if [[ -n "$GBOARD_ID" ]]; then
  adb shell ime set "$GBOARD_ID"
elif [[ -n "$LATIN_ID" ]]; then
  adb shell ime set "$LATIN_ID"
else
  echo "No known software Latin keyboard is installed; recording actual IME state before tests." >&2
fi

{
  echo "expected_api_level=$ACTUAL_API_LEVEL"
  echo "display_size=$(adb shell wm size | tr -d '\r')"
  echo "display_density=$(adb shell wm density | tr -d '\r')"
  echo "show_ime_with_hard_keyboard=$(adb shell settings get secure show_ime_with_hard_keyboard | tr -d '\r')"
  echo "default_input_method=$(adb shell settings get secure default_input_method | tr -d '\r')"
  echo "available_input_methods:"
  printf '%s\n' "$AVAILABLE_IMES"
} > "$DIAG_DIR/pre-test-device-state.txt"
adb devices -l > "$DIAG_DIR/pre-test-adb-devices.txt" 2>&1
adb shell dumpsys window windows > "$DIAG_DIR/pre-test-window-windows.txt" 2>&1
adb shell dumpsys input_method > "$DIAG_DIR/pre-test-input-method.txt" 2>&1
adb logcat -c || true

cd source
./gradlew --no-daemon :app:connectedDebugAndroidTest
