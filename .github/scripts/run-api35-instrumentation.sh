#!/usr/bin/env bash
set -Eeuo pipefail

# Keep diagnostics outside Gradle's connected-test report tree: the Android
# test task deletes that tree before execution, which otherwise erases evidence.
DIAG_DIR="source/ASGARD/build/api35-emulator-diagnostics"
mkdir -p "$DIAG_DIR"

capture_diagnostics() {
  local exit_status="${1:-1}"
  local label="${2:-failure}"
  mkdir -p "$DIAG_DIR"
  echo "Collecting API 35 emulator diagnostics (label=$label, exit=$exit_status)." >&2

  adb shell settings get secure show_ime_with_hard_keyboard > "$DIAG_DIR/$label-show_ime_with_hard_keyboard.txt" 2>&1 || true
  adb shell settings get secure default_input_method > "$DIAG_DIR/$label-default_input_method.txt" 2>&1 || true
  adb shell ime list -s > "$DIAG_DIR/$label-available-input-methods.txt" 2>&1 || true
  adb shell dumpsys window windows > "$DIAG_DIR/$label-window-windows.txt" 2>&1 || true
  adb shell dumpsys input_method > "$DIAG_DIR/$label-input-method.txt" 2>&1 || true
  adb shell dumpsys activity activities > "$DIAG_DIR/$label-activity-activities.txt" 2>&1 || true
  adb shell dumpsys activity processes > "$DIAG_DIR/$label-activity-processes.txt" 2>&1 || true
  adb logcat -d -t 16000 -v threadtime > "$DIAG_DIR/$label-logcat.txt" 2>&1 || true

  return 0
}

on_preflight_error() {
  local exit_status="$?"
  trap - ERR
  capture_diagnostics "$exit_status" "preflight-error"
  exit "$exit_status"
}
trap on_preflight_error ERR

get_focus_state() {
  adb shell dumpsys window | grep -E 'mCurrentFocus|mFocusedApp' || true
}

echo "Waiting for API 35 emulator..."
adb wait-for-device
adb shell input keyevent KEYCODE_WAKEUP || true
adb shell wm dismiss-keyguard || true
adb shell settings put secure show_ime_with_hard_keyboard 1

# Select Gboard when present; keep all compound shell syntax inside this Bash process.
AVAILABLE_IMES="$(adb shell ime list -s | tr -d '\r')"
GBOARD_ID="$(printf '%s\n' "$AVAILABLE_IMES" | grep -m1 '^com.google.android.inputmethod.latin/' || true)"
if [[ -n "$GBOARD_ID" ]]; then
  adb shell ime set "$GBOARD_ID"
fi

echo "=== API 35 emulator input preflight (initial) ==="
echo "show_ime_with_hard_keyboard=$(adb shell settings get secure show_ime_with_hard_keyboard | tr -d '\r')"
echo "default_input_method=$(adb shell settings get secure default_input_method | tr -d '\r')"
echo "available_input_methods:"
printf '%s\n' "$AVAILABLE_IMES"
echo "input_method_state:"
adb shell dumpsys input_method | grep -E 'mCurMethodId|mInputShown|mShowRequested|mInteractive' | head -n 20 || true
FOCUS_STATE="$(get_focus_state)"
printf '%s\n' "$FOCUS_STATE"
printf '%s\n' "$FOCUS_STATE" > "$DIAG_DIR/preflight-initial-window-focus.txt"

# The Android 35 TCG cold boot can leave focus on SDK Setup or with no
# current window even after boot_completed. UI tests are only meaningful once
# the actual Pixel HOME launcher owns both current focus and focused app.
HOME_FOCUS_PATTERN='com.google.android.apps.nexuslauncher.*NexusLauncherActivity'
if grep -q 'Application Not Responding: com.google.android.apps.nexuslauncher' <<< "$FOCUS_STATE" ||
   ! grep -q "mCurrentFocus=.*$HOME_FOCUS_PATTERN" <<< "$FOCUS_STATE" ||
   ! grep -q "mFocusedApp=.*$HOME_FOCUS_PATTERN" <<< "$FOCUS_STATE"; then
  echo "Android HOME focus is not ready (ANR/null/SDK Setup/other activity); capturing state and normalizing HOME." >&2
  capture_diagnostics 0 "home-focus-before-recovery"

  if grep -q 'Application Not Responding: com.google.android.apps.nexuslauncher' <<< "$FOCUS_STATE"; then
    adb shell am force-stop com.google.android.apps.nexuslauncher || true
  fi
  if grep -q 'com.google.android.googlesdksetup/.DefaultActivity' <<< "$FOCUS_STATE" ||
     grep -q 'mCurrentFocus=null' <<< "$FOCUS_STATE"; then
    adb shell am force-stop com.google.android.googlesdksetup || true
  fi
  adb shell input keyevent KEYCODE_HOME || true
  adb shell am start -W -n com.google.android.apps.nexuslauncher/com.google.android.apps.nexuslauncher.NexusLauncherActivity || true
  sleep 4

  FOCUS_STATE="$(get_focus_state)"
  echo "=== API 35 emulator focus after explicit Pixel HOME launch ==="
  printf '%s\n' "$FOCUS_STATE"
  printf '%s\n' "$FOCUS_STATE" > "$DIAG_DIR/preflight-post-recovery-window-focus.txt"
fi

# Do not start Espresso while the emulator has no real, healthy HOME focus.
if grep -q 'Application Not Responding: com.google.android.apps.nexuslauncher' <<< "$FOCUS_STATE" ||
   ! grep -q "mCurrentFocus=.*$HOME_FOCUS_PATTERN" <<< "$FOCUS_STATE" ||
   ! grep -q "mFocusedApp=.*$HOME_FOCUS_PATTERN" <<< "$FOCUS_STATE"; then
  echo "Android HOME focus is still not healthy; refusing to run API 35 instrumentation." >&2
  capture_diagnostics 2 "home-focus-not-ready"
  exit 2
fi

# Store a clean pre-test state before Gradle starts and clears its own report tree.
capture_diagnostics 0 "pre-test"
trap - ERR
adb logcat -c || true

if (cd source && ./gradlew --no-daemon :app:connectedDebugAndroidTest); then
  echo "API 35 instrumentation tests completed successfully."
else
  test_status="$?"
  echo "API 35 instrumentation tests failed; collecting emulator diagnostics." >&2
  capture_diagnostics "$test_status" "post-test-failure"
  exit "$test_status"
fi
