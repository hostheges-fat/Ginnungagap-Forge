#!/usr/bin/env bash
set -Eeuo pipefail

# Keep diagnostics outside Gradle's connected-test report tree: the Android
# test task deletes that tree before execution, which otherwise erases evidence.
DIAG_DIR="source/ASGARD/build/api37-emulator-diagnostics"
mkdir -p "$DIAG_DIR"

capture_adb_with_timeout() {
  local output_path="$1"
  shift
  local command_status=0

  # A disconnected emulator makes adb shell wait forever by default. Keep each
  # remote probe bounded so a failed device cannot consume the entire CI job.
  if timeout --foreground --signal=TERM --kill-after=2s 7s adb "$@" > "$output_path" 2>&1; then
    return 0
  else
    command_status="$?"
    printf '\n[diagnostic command timed out or failed; exit=%s]\n' "$command_status" >> "$output_path"
    return 0
  fi
}

capture_diagnostics() {
  local exit_status="${1:-1}"
  local label="${2:-failure}"
  mkdir -p "$DIAG_DIR"
  echo "Collecting bounded API 37 emulator diagnostics (label=$label, exit=$exit_status)." >&2

  {
    echo "captured_at_utc=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    echo "diagnostic_label=$label"
    echo "original_exit_status=$exit_status"
  } > "$DIAG_DIR/$label-host-state.txt"
  ps -eo pid,ppid,stat,etime,args | grep -E '[e]mulator|[q]emu-system' >> "$DIAG_DIR/$label-host-state.txt" || true
  free -h >> "$DIAG_DIR/$label-host-state.txt" 2>&1 || true
  df -h "$RUNNER_TEMP" >> "$DIAG_DIR/$label-host-state.txt" 2>&1 || true

  timeout --foreground --signal=TERM --kill-after=2s 7s adb devices -l > "$DIAG_DIR/$label-adb-devices.txt" 2>&1 || true
  capture_adb_with_timeout "$DIAG_DIR/$label-show_ime_with_hard_keyboard.txt" shell settings get secure show_ime_with_hard_keyboard
  capture_adb_with_timeout "$DIAG_DIR/$label-default_input_method.txt" shell settings get secure default_input_method
  capture_adb_with_timeout "$DIAG_DIR/$label-available-input-methods.txt" shell ime list -s
  capture_adb_with_timeout "$DIAG_DIR/$label-window-windows.txt" shell dumpsys window windows
  capture_adb_with_timeout "$DIAG_DIR/$label-input-method.txt" shell dumpsys input_method
  capture_adb_with_timeout "$DIAG_DIR/$label-activity-activities.txt" shell dumpsys activity activities
  capture_adb_with_timeout "$DIAG_DIR/$label-activity-processes.txt" shell dumpsys activity processes
  capture_adb_with_timeout "$DIAG_DIR/$label-logcat.txt" logcat -d -t 16000 -v threadtime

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
  timeout --foreground --signal=TERM --kill-after=2s 8s adb shell dumpsys window | grep -E 'mCurrentFocus|mFocusedApp' || true
}

echo "Waiting for API 37 emulator..."
if ! timeout --foreground --signal=TERM --kill-after=3s 120s adb wait-for-device; then
  echo "API 37 emulator did not remain available during preflight." >&2
  capture_diagnostics 124 "device-wait-timeout"
  exit 124
fi
ACTUAL_API_LEVEL="$(adb shell getprop ro.build.version.sdk | tr -d '\r')"
if [ "$ACTUAL_API_LEVEL" != "37" ]; then
  echo "Expected Android API 37 emulator, but runtime reports API $ACTUAL_API_LEVEL." >&2
  capture_diagnostics 2 "unexpected-api-level"
  exit 2
fi
echo "Confirmed Android runtime API level: $ACTUAL_API_LEVEL"

adb shell input keyevent KEYCODE_WAKEUP || true
adb shell wm dismiss-keyguard || true
adb shell settings put secure show_ime_with_hard_keyboard 1

# Select Gboard when present; keep all compound shell syntax inside this Bash process.
AVAILABLE_IMES="$(adb shell ime list -s | tr -d '\r')"
GBOARD_ID="$(printf '%s\n' "$AVAILABLE_IMES" | grep -m1 '^com.google.android.inputmethod.latin/' || true)"
if [[ -n "$GBOARD_ID" ]]; then
  adb shell ime set "$GBOARD_ID"
fi

echo "=== API 37 emulator input preflight (initial) ==="
echo "show_ime_with_hard_keyboard=$(adb shell settings get secure show_ime_with_hard_keyboard | tr -d '\r')"
echo "default_input_method=$(adb shell settings get secure default_input_method | tr -d '\r')"
echo "available_input_methods:"
printf '%s\n' "$AVAILABLE_IMES"
echo "input_method_state:"
adb shell dumpsys input_method | grep -E 'mCurMethodId|mInputShown|mShowRequested|mInteractive' | head -n 20 || true
FOCUS_STATE="$(get_focus_state)"
printf '%s\n' "$FOCUS_STATE"
printf '%s\n' "$FOCUS_STATE" > "$DIAG_DIR/preflight-initial-window-focus.txt"

# The Android 37 TCG cold boot can leave focus on SDK Setup or with no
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
  echo "=== API 37 emulator focus after explicit Pixel HOME launch ==="
  printf '%s\n' "$FOCUS_STATE"
  printf '%s\n' "$FOCUS_STATE" > "$DIAG_DIR/preflight-post-recovery-window-focus.txt"
fi

# Do not start Espresso while the emulator has no real, healthy HOME focus.
if grep -q 'Application Not Responding: com.google.android.apps.nexuslauncher' <<< "$FOCUS_STATE" ||
   ! grep -q "mCurrentFocus=.*$HOME_FOCUS_PATTERN" <<< "$FOCUS_STATE" ||
   ! grep -q "mFocusedApp=.*$HOME_FOCUS_PATTERN" <<< "$FOCUS_STATE"; then
  echo "Android HOME focus is still not healthy; refusing to run API 37 instrumentation." >&2
  capture_diagnostics 2 "home-focus-not-ready"
  exit 2
fi

# Store a clean pre-test state before Gradle starts and clears its own report tree.
capture_diagnostics 0 "pre-test"
trap - ERR
adb logcat -c || true

# Capture the exact Gradle consistent-resolution graph before instrumentation.
# This is diagnostic only: dependencyInsight failures are recorded but do not
# alter the build or suppress the real connected-test result.
{
  cd source
  echo "=== debugCompileClasspath: concurrent-futures ==="
  ./gradlew --no-daemon :app:dependencyInsight --configuration debugCompileClasspath --dependency androidx.concurrent:concurrent-futures || true

  echo "=== debugAndroidTestCompileClasspath: concurrent-futures ==="
  ./gradlew --no-daemon :app:dependencyInsight --configuration debugAndroidTestCompileClasspath --dependency androidx.concurrent:concurrent-futures || true
  echo "=== debugAndroidTestRuntimeClasspath: concurrent-futures ==="
  ./gradlew --no-daemon :app:dependencyInsight --configuration debugAndroidTestRuntimeClasspath --dependency androidx.concurrent:concurrent-futures || true

  echo "=== debugAndroidTestRuntimeClasspath: concurrent-futures-ktx ==="
  ./gradlew --no-daemon :app:dependencyInsight --configuration debugAndroidTestRuntimeClasspath --dependency androidx.concurrent:concurrent-futures-ktx || true

  echo "=== debugRuntimeClasspath: concurrent-futures ==="
  ./gradlew --no-daemon :app:dependencyInsight --configuration debugRuntimeClasspath --dependency androidx.concurrent:concurrent-futures || true
  echo "=== debugAndroidTestRuntimeClasspath: full dependency tree ==="
  ./gradlew --no-daemon :app:dependencies --configuration debugAndroidTestRuntimeClasspath || true

  echo "=== debugAndroidTestCompileClasspath: ui-test-junit4 ==="
  ./gradlew --no-daemon :app:dependencyInsight --configuration debugAndroidTestCompileClasspath --dependency androidx.compose.ui:ui-test-junit4 || true

  echo "=== debugAndroidTestCompileClasspath: ui-test-manifest ==="
  ./gradlew --no-daemon :app:dependencyInsight --configuration debugAndroidTestCompileClasspath --dependency androidx.compose.ui:ui-test-manifest || true

  echo "=== debugAndroidTestCompileClasspath: espresso-core ==="
  ./gradlew --no-daemon :app:dependencyInsight --configuration debugAndroidTestCompileClasspath --dependency androidx.test.espresso:espresso-core || true
} > "$DIAG_DIR/dependency-insight.txt" 2>&1

if (cd source && ./gradlew --no-daemon :app:connectedDebugAndroidTest); then
  echo "API 37 instrumentation tests completed successfully."
else
  test_status="$?"
  echo "API 37 instrumentation tests failed; collecting emulator diagnostics." >&2
  capture_diagnostics "$test_status" "post-test-failure"
  exit "$test_status"
fi
