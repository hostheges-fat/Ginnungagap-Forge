#!/usr/bin/env bash
set -Eeuo pipefail

ROOT_DIR="${GITHUB_WORKSPACE:-$PWD}"
SOURCE_DIR="$ROOT_DIR/source"
DIAG_DIR="$SOURCE_DIR/ASGARD/build/api32-full-emulator-diagnostics"
mkdir -p "$DIAG_DIR"

capture_state() {
  local label="$1"
  mkdir -p "$DIAG_DIR"
  {
    echo "captured_at_utc=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    echo "expected_api_level=32"
    echo "display_size=$(adb shell wm size | tr -d '\r')"
    echo "display_density=$(adb shell wm density | tr -d '\r')"
    echo "show_ime_with_hard_keyboard=$(adb shell settings get secure show_ime_with_hard_keyboard | tr -d '\r')"
    echo "default_input_method=$(adb shell settings get secure default_input_method | tr -d '\r')"
    echo "available_input_methods:"
    adb shell ime list -s | tr -d '\r'
  } > "$DIAG_DIR/$label-device-state.txt"
  adb devices -l > "$DIAG_DIR/$label-adb-devices.txt" 2>&1 || true
  adb shell dumpsys window windows > "$DIAG_DIR/$label-window-windows.txt" 2>&1 || true
  adb shell dumpsys input_method > "$DIAG_DIR/$label-input-method.txt" 2>&1 || true
  adb logcat -d -t 16000 -v threadtime > "$DIAG_DIR/$label-logcat.txt" 2>&1 || true
}

on_error() {
  local status="$?"
  trap - ERR
  echo "failure_exit_status=$status" > "$DIAG_DIR/failure-summary.txt"
  capture_state "failure"
  exit "$status"
}
trap on_error ERR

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
adb shell settings put secure show_ime_with_hard_keyboard 1
AVAILABLE_IMES="$(adb shell ime list -s | tr -d '\r')"
GBOARD_ID="$(printf '%s\n' "$AVAILABLE_IMES" | grep -m1 '^com.google.android.inputmethod.latin/' || true)"
LATIN_ID="$(printf '%s\n' "$AVAILABLE_IMES" | grep -m1 '^com.android.inputmethod.latin/' || true)"
if [[ -n "$GBOARD_ID" ]]; then
  adb shell ime set "$GBOARD_ID"
elif [[ -n "$LATIN_ID" ]]; then
  adb shell ime set "$LATIN_ID"
fi
capture_state "pre-test"
adb logcat -c || true

# The Android Unified Test Platform asks Central for JUnit 1.13.3 artifacts.
# Scope the GCS mirror to those groups in this ephemeral checkout only.
python3 - "$SOURCE_DIR/settings.gradle.kts" <<'PY'
from pathlib import Path
import sys

settings = Path(sys.argv[1])
text = settings.read_text()
old = '                includeGroup("org.slf4j")'
new = old + '\n                includeGroup("org.junit.platform")\n                includeGroup("org.opentest4j")'
if text.count(old) != 1:
    raise SystemExit("Expected exactly one existing scoped GCS mirror content filter; refusing to patch settings.")
patched = text.replace(old, new, 1)
if patched.count('includeGroup("org.junit.platform")') != 1 or patched.count('includeGroup("org.opentest4j")') != 1:
    raise SystemExit("Scoped mirror filter validation failed.")
settings.write_text(patched)
print("Applied temporary runner-only GCS Maven Central mirror filters for org.junit.platform and org.opentest4j.")
PY

cd "$SOURCE_DIR"
./gradlew --no-daemon :app:connectedDebugAndroidTest
capture_state "post-test-success"
