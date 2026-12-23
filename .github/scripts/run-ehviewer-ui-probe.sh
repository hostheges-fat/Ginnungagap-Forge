#!/usr/bin/env bash
set -Eeuo pipefail

# Diagnostic UI probe: installs a debuggable build of the pinned source, skips
# first-run gates via app-private preferences, captures key screens and prints
# downscaled screenshots as workflow-command annotations for text-only review.
OUT="ui-probe/out"
mkdir -p "$OUT"
APK_PATH="${APP_APK:?APP_APK env is not set}"

echo "Waiting for emulator..."
timeout --foreground --signal=TERM --kill-after=3s 150s adb wait-for-device
adb shell input keyevent KEYCODE_WAKEUP || true
adb shell wm dismiss-keyguard || true
adb shell settings put system accelerometer_rotation 0 || true
adb shell settings put system user_rotation 0 || true
adb shell input keyevent 82 || true

# If Android 17 shows the screen-record consent prompt on first capture, accept it.
adb exec-out screencap -p > /tmp/warmup.png 2>/dev/null || true
sleep 1
adb shell uiautomator dump /sdcard/warmup_ui.xml >/dev/null 2>&1 || true
adb pull /sdcard/warmup_ui.xml /tmp/warmup_ui.xml >/dev/null 2>&1 || true
python3 - /tmp/warmup_ui.xml > /tmp/warmup_tap.txt <<'PY' || true
import re, sys
try:
    s = open(sys.argv[1], encoding="utf-8", errors="ignore").read()
except Exception:
    sys.exit(0)
for m in re.finditer(r'<node[^>]*>', s):
    tag = m.group(0)
    t = re.search(r'text="([^"]*)"', tag)
    b = re.search(r'bounds="\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]"', tag)
    if t and b and t.group(1).strip().upper() in ("START", "ALLOW", "CONTINUE", "允许", "开始", "继续"):
        x1, y1, x2, y2 = map(int, b.groups())
        print((x1 + x2) // 2, (y1 + y2) // 2)
        break
PY
if [ -s /tmp/warmup_tap.txt ]; then
  read -r WX WY < /tmp/warmup_tap.txt
  adb shell input tap "$WX" "$WY" || true
  sleep 2
fi

echo "Installing $APK_PATH"
adb install -r "$APK_PATH" > "$OUT/install.log" 2>&1 || { cat "$OUT/install.log"; exit 1; }

# Skip first-run gates in the debuggable probe build so MainActivity opens home.
cat > "$OUT/preferences.xml" <<'EOF'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <boolean name="show_warning" value="false" />
    <boolean name="ask_analytics" value="false" />
    <boolean name="select_site" value="false" />
    <boolean name="need_sign_in" value="false" />
    <boolean name="show_eh_events" value="false" />
</map>
EOF
adb push "$OUT/preferences.xml" /data/local/tmp/eh_probe_preferences.xml >/dev/null
adb shell "run-as ehviewer.pro.max mkdir -p shared_prefs" || true
adb shell "run-as ehviewer.pro.max sh -c 'cat /data/local/tmp/eh_probe_preferences.xml > shared_prefs/ehviewer.pro.max_preferences.xml'" || true

adb logcat -c || true
echo "Launching Ehviewer Pro Max"
adb shell am start -W -n ehviewer.pro.max/com.hippo.ehviewer.ui.MainActivity > "$OUT/launch.log" 2>&1 || true
sleep 8

capture() {
  local name="$1"
  adb exec-out screencap -p > "$OUT/$name.png" 2>/dev/null || true
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || true
  adb pull /sdcard/ui.xml "$OUT/$name.xml" >/dev/null 2>&1 || true
  echo "captured $name"
}

tap_from_dump() {
  local file="$1" mode="$2" arg="$3"
  python3 - "$file" "$mode" "$arg" <<'PY' || true
import re, sys
path, mode, arg = sys.argv[1], sys.argv[2], sys.argv[3]
try:
    s = open(path, encoding="utf-8", errors="ignore").read()
except Exception:
    sys.exit(0)
nodes = []
for m in re.finditer(r'<node[^>]*>', s):
    tag = m.group(0)
    def attr(k):
        a = re.search(k + r'="([^"]*)"', tag)
        return a.group(1) if a else ""
    b = re.search(r'bounds="\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]"', tag)
    if not b:
        continue
    x1, y1, x2, y2 = map(int, b.groups())
    if x2 <= x1 or y2 <= y1:
        continue
    nodes.append(dict(x1=x1, y1=y1, x2=x2, y2=y2, text=attr("text"),
                      rid=attr("resource-id"), click=attr("clickable") == "true"))
sw = max((n["x2"] for n in nodes), default=1080)
sh = max((n["y2"] for n in nodes), default=2400)
pick = None
if mode == "rid":
    pick = next((n for n in nodes if n["rid"].endswith(arg)), None)
elif mode == "text":
    pick = next((n for n in nodes if n["text"].strip() == arg), None) or \
           next((n for n in nodes if arg in n["text"]), None)
elif mode == "avatar":
    cands = [n for n in nodes if n["click"] and n["x2"] < sw * 0.9
             and n["y1"] < sh * 0.26 and n["y2"] < sh * 0.30
             and (n["x2"] - n["x1"]) < sw * 0.35]
    pick = min(cands, key=lambda n: (n["x2"] - n["x1"]) * (n["y2"] - n["y1"]), default=None)
if pick:
    print((pick["x1"] + pick["x2"]) // 2, (pick["y1"] + pick["y2"]) // 2)
PY
}

tap_at() {
  local x="$1" y="$2"
  adb shell input tap "$x" "$y" || true
}

dismiss_dialogs() {
  local round
  for round in 1 2 3; do
    adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || true
    adb pull /sdcard/ui.xml "$OUT/dialog.xml" >/dev/null 2>&1 || true
    python3 - "$OUT/dialog.xml" > "$OUT/tap.txt" <<'PY' || true
import re, sys
try:
    s = open(sys.argv[1], encoding="utf-8", errors="ignore").read()
except Exception:
    sys.exit(0)
labels = ("NOT NOW", "GOT IT", "知道了", "暂不", "跳过", "ALLOW", "GRANT", "OK", "确定")
found = []
for m in re.finditer(r'<node[^>]*>', s):
    tag = m.group(0)
    t = re.search(r'text="([^"]*)"', tag)
    b = re.search(r'bounds="\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]"', tag)
    if t and b:
        v = t.group(1).strip()
        if v in labels:
            x1, y1, x2, y2 = map(int, b.groups())
            found.append((labels.index(v), (x1 + x2) // 2, (y1 + y2) // 2))
if found:
    found.sort()
    print(found[0][1], found[0][2])
PY
    if [ -s "$OUT/tap.txt" ]; then
      read -r TX TY < "$OUT/tap.txt"
      adb shell input tap "$TX" "$TY" || true
      sleep 2
    else
      break
    fi
  done
}

dismiss_dialogs
capture "home"

# Open drawer from the search-bar menu button, falling back to an edge swipe.
read -r TX TY < <(tap_from_dump "$OUT/home.xml" rid "search_menu") || true
if [ -n "${TX:-}" ]; then
  tap_at "$TX" "$TY"; sleep 2
else
  adb shell input swipe 4 900 700 900 280 || true
  sleep 2
fi
capture "drawer"

# Tap avatar in the drawer header, then confirm the dialog to open the option sheet.
read -r TX TY < <(tap_from_dump "$OUT/drawer.xml" avatar "avatar") || true
if [ -n "${TX:-}" ]; then tap_at "$TX" "$TY"; else tap_at 131 389; fi
sleep 2
capture "avatar-confirm"
read -r TX TY < <(tap_from_dump "$OUT/avatar-confirm.xml" rid "button1") || true
if [ -z "${TX:-}" ]; then
  read -r TX TY < <(tap_from_dump "$OUT/avatar-confirm.xml" text "Yes") || true
fi
if [ -z "${TX:-}" ]; then
  read -r TX TY < <(tap_from_dump "$OUT/avatar-confirm.xml" text "是") || true
fi
if [ -n "${TX:-}" ]; then tap_at "$TX" "$TY"; sleep 2; fi
capture "avatar-popup"
adb shell input keyevent KEYCODE_BACK || true
sleep 1

# Open settings from the drawer; if it closed with back, reopen the drawer first.
tap_settings() {
  local f="$1"
  read -r TX TY < <(tap_from_dump "$f" text "设置") || true
  if [ -z "${TX:-}" ]; then
    read -r TX TY < <(tap_from_dump "$f" text "Settings") || true
  fi
  if [ -n "${TX:-}" ]; then tap_at "$TX" "$TY"; sleep 2; return 0; fi
  return 1
}
if ! tap_settings "$OUT/drawer.xml"; then
  adb shell input swipe 4 900 700 900 280 || true
  sleep 2
  capture "drawer2"
  tap_settings "$OUT/drawer2.xml" || true
fi
capture "settings"
read -r TX TY < <(tap_from_dump "$OUT/settings.xml" text "EH") || true
if [ -n "${TX:-}" ]; then tap_at "$TX" "$TY"; sleep 2; capture "settings-eh"; fi
adb shell input keyevent KEYCODE_BACK || true
sleep 1

DENSITY_DPI="$(adb shell wm density | tr -dc '0-9')"
DENSITY_DPI="${DENSITY_DPI:-420}"
python3 - "$OUT" "$DENSITY_DPI" <<'PY' | tee "$OUT/ui-audit.txt" | tee -a "$GITHUB_STEP_SUMMARY"
import re, sys, glob, os
out, dpi = sys.argv[1], int(sys.argv[2] or 420)
min_dp = 24.0
scale = dpi / 160.0
total_overlaps = total_clips = total_small = 0
print("\n## Ehviewer UI layout audit (emulator diagnostic)\n")
for path in sorted(glob.glob(os.path.join(out, "*.xml"))):
    name = os.path.basename(path)[:-4]
    try:
        s = open(path, encoding="utf-8", errors="ignore").read()
    except Exception:
        continue
    nodes = []
    for idx, m in enumerate(re.finditer(r'<node[^>]*>', s)):
        tag = m.group(0)
        def attr(k):
            a = re.search(k + r'="([^"]*)"', tag)
            return a.group(1) if a else ""
        b = re.search(r'bounds="\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]"', tag)
        if not b:
            continue
        x1, y1, x2, y2 = map(int, b.groups())
        nodes.append(dict(i=idx, x1=x1, y1=y1, x2=x2, y2=y2,
                          text=attr("text"), rid=attr("resource-id"),
                          cls=attr("class"), click=attr("clickable") == "true"))
    texts = [n for n in nodes if (n["text"] or n["rid"]) and n["x2"] > n["x1"] and n["y2"] > n["y1"]]
    overlaps = []
    for a_i in range(len(texts)):
        a = texts[a_i]
        for b_i in range(a_i + 1, len(texts)):
            b = texts[b_i]
            ix1, iy1 = max(a["x1"], b["x1"]), max(a["y1"], b["y1"])
            ix2, iy2 = min(a["x2"], b["x2"]), min(a["y2"], b["y2"])
            if ix2 <= ix1 or iy2 <= iy1:
                continue
            contains = (a["x1"] <= b["x1"] and a["y1"] <= b["y1"] and a["x2"] >= b["x2"] and a["y2"] >= b["y2"]) or \
                       (b["x1"] <= a["x1"] and b["y1"] <= a["y1"] and b["x2"] >= a["x2"] and b["y2"] >= a["y2"])
            if contains:
                continue
            inter = (ix2 - ix1) * (iy2 - iy1)
            smaller = min((a["x2"] - a["x1"]) * (a["y2"] - a["y1"]), (b["x2"] - b["x1"]) * (b["y2"] - b["y1"]))
            if smaller > 0 and inter / smaller >= 0.35:
                overlaps.append((a.get("text") or a.get("rid"), b.get("text") or b.get("rid")))
    screen_w = max((n["x2"] for n in nodes), default=1080)
    screen_h = max((n["y2"] for n in nodes), default=2400)
    clips = [n for n in texts if n["x1"] < -2 or n["y1"] < -2 or n["x2"] > screen_w + 2 or n["y2"] > screen_h + 2]
    small = [n for n in nodes if n["click"] and n["x2"] > n["x1"] and n["y2"] > n["y1"]
             and (min(n["x2"] - n["x1"], n["y2"] - n["y1"]) / scale) < min_dp]
    total_overlaps += len(overlaps); total_clips += len(clips); total_small += len(small)
    labels = []
    for n in texts:
        v = (n["text"] or "").strip()
        if v and v not in labels:
            labels.append(v)
    print(f"### {name}: text_nodes={len(texts)} overlaps={len(overlaps)} clipped={len(clips)} small_touch={len(small)}")
    if labels:
        print("- texts: " + " | ".join(labels[:30]))
    for o in overlaps[:12]:
        print(f"- overlap: `{o[0][:48]}` × `{o[1][:48]}`")
    for c in clips[:8]:
        print(f"- clipped: `{(c['text'] or c['rid'])[:48]}` bounds=({c['x1']},{c['y1']})-({c['x2']},{c['y2']}) screen={screen_w}x{screen_h}")
    for sm in small[:8]:
        print(f"- small_touch: `{(sm['text'] or sm['rid'] or sm['cls'])[:48]}` {(sm['x2']-sm['x1'])/scale:.1f}x{(sm['y2']-sm['y1'])/scale:.1f}dp")
print(f"\nTOTAL overlaps={total_overlaps} clipped={total_clips} small_touch={total_small} (density={dpi}dpi)")
PY

adb logcat -d -t 4000 > "$OUT/logcat.txt" 2>&1 || true
echo "UI probe finished."
