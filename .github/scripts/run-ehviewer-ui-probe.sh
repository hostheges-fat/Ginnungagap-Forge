#!/usr/bin/env bash
set -Eeuo pipefail

OUT="ui-probe/out"
mkdir -p "$OUT"
APK_PATH="${APP_APK:?APP_APK env is not set}"

note() {
  python3 -c 'import sys; print("::notice title=ui-nav::" + sys.argv[1][:350])' "$1" || true
}

echo "Waiting for emulator..."
timeout --foreground --signal=TERM --kill-after=3s 150s adb wait-for-device
adb shell input keyevent KEYCODE_WAKEUP || true
adb shell wm dismiss-keyguard || true
adb shell settings put system accelerometer_rotation 0 || true
adb shell settings put system user_rotation 0 || true
adb shell input keyevent 82 || true

# Warm-up capture: accept the Android 17 screen-record consent prompt if shown.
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
adb shell am start -W -n ehviewer.pro.max/com.hippo.ehviewer.ui.MainActivity > "$OUT/launch.log" 2>&1 || true
sleep 8

dump_ui() {
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || true
  adb pull /sdcard/ui.xml "$1" >/dev/null 2>&1 || true
}

capture() {
  local name="$1"
  adb exec-out screencap -p > "$OUT/$name.png" 2>/dev/null || true
  dump_ui "$OUT/$name.xml"
  echo "captured $name"
}

path_of() {
  python3 - "$1" "$2" <<'PY' || true
import re, sys
path, mode = sys.argv[1], sys.argv[2]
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
                      rid=attr("resource-id"), click=attr("clickable") == "true",
                      cls=attr("class")))
sw = max((n["x2"] for n in nodes), default=1080)
sh = max((n["y2"] for n in nodes), default=2400)
pick = None
if mode.startswith("text="):
    labels = [x for x in mode[5:].split("|") if x]
    for lab in labels:
        pick = next((n for n in nodes if n["text"].strip() == lab), None)
        if pick: break
        pick = next((n for n in nodes if lab in n["text"]), None)
        if pick: break
elif mode.startswith("rid="):
    pick = next((n for n in nodes if n["rid"].endswith(mode[4:])), None)
elif mode == "card_title":
    cands = [n for n in nodes if n["rid"].endswith(":id/title") and n["y1"] > sh * 0.28
             and n["text"].strip() and n["x2"] > n["x1"] and n["y2"] > n["y1"]]
    pick = min(cands, key=lambda n: n["y1"], default=None)
elif mode == "avatar":
    cands = [n for n in nodes if n["click"]
             and n["x1"] >= 0 and n["x2"] < sw * 0.55
             and n["y1"] < sh * 0.30 and n["y2"] < sh * 0.32
             and (n["x2"] - n["x1"]) < sw * 0.40 and (n["y2"] - n["y1"]) < sh * 0.20
             and 6000 <= (n["x2"] - n["x1"]) * (n["y2"] - n["y1"]) <= 350000]
    pick = min(cands, key=lambda n: (n["x2"] - n["x1"]) * (n["y2"] - n["y1"]), default=None)
if pick:
    print((pick["x1"] + pick["x2"]) // 2, (pick["y1"] + pick["y2"]) // 2)
PY
}

tap_mode() {
  local file="$1" mode="$2"
  local line
  line="$(path_of "$file" "$mode")"
  if [ -n "$line" ]; then
    read -r TX TY <<< "$line"
    adb shell input tap "$TX" "$TY" || true
    return 0
  fi
  return 1
}

has_text() {
  grep -qF -- "$2" "$1" 2>/dev/null
}

# Dismiss first-run notices (storage permission prompt, quick-search tip/panel).
dismissed=0
for round in 1 2 3 4; do
  dump_ui "$OUT/dialog.xml"
  if has_text "$OUT/dialog.xml" "Grant file management permission" || has_text "$OUT/dialog.xml" "Quick search" && has_text "$OUT/dialog.xml" "GOT IT"; then
    if tap_mode "$OUT/dialog.xml" "text=NOT NOW|暂不|GOT IT|知道了"; then dismissed=$((dismissed+1)); sleep 2; continue; fi
  fi
  if tap_mode "$OUT/dialog.xml" "text=NOT NOW|GOT IT|知道了"; then dismissed=$((dismissed+1)); sleep 2; continue; fi
  if has_text "$OUT/dialog.xml" "Tap" && has_text "$OUT/dialog.xml" "Quick search"; then
    adb shell input keyevent KEYCODE_BACK || true; dismissed=$((dismissed+1)); sleep 1; continue
  fi
  break
done
if [ "$dismissed" -gt 0 ]; then note "dismissed $dismissed notices"; fi

capture "home"

# Open left navigation drawer.
if ! tap_mode "$OUT/home.xml" "rid=search_menu"; then
  adb shell input swipe 4 1200 760 1200 300 || true
fi
sleep 2
dump_ui "$OUT/drawer_probe.xml"
if ! has_text "$OUT/drawer_probe.xml" "Settings" && ! has_text "$OUT/drawer_probe.xml" "设置"; then
  adb shell input swipe 4 1200 760 1200 300 || true
  sleep 2
fi
capture "drawer"
if has_text "$OUT/drawer.xml" "Settings" || has_text "$OUT/drawer.xml" "设置"; then note "drawer open ok"; else note "drawer check failed"; fi

# Avatar -> confirm -> option sheet.
# Tap the drawer header avatar by layout (50dp from left, 148dp from top); the forest of
# small clickables behind the open drawer (home hamburger, legacy nav) fools node picking.
AV_DPI="$(adb shell wm density | tr -dc '0-9')"; AV_DPI="${AV_DPI:-420}"
AX=$(( 50 * AV_DPI / 160 )); AY=$(( 148 * AV_DPI / 160 ))
adb shell input tap "$AX" "$AY" || true
note "avatar tapped $AX $AY"
sleep 2
capture "avatar-confirm"
if has_text "$OUT/avatar-confirm.xml" "Yes" || has_text "$OUT/avatar-confirm.xml" "是"; then note "confirm dialog ok"; fi
if ! tap_mode "$OUT/avatar-confirm.xml" "rid=button1"; then
  tap_mode "$OUT/avatar-confirm.xml" "text=YES|Yes|是|确定|OK" || true
fi
sleep 2
capture "avatar-popup"
if has_text "$OUT/avatar-popup.xml" "Take a photograph" || has_text "$OUT/avatar-popup.xml" "拍照"; then
  if has_text "$OUT/avatar-popup.xml" "更改头像" || has_text "$OUT/avatar-popup.xml" "Change avatar"; then note "avatar sheet ok"; else
    if has_text "$OUT/avatar-popup.xml" "更改背景" || has_text "$OUT/avatar-popup.xml" "Change background"; then note "avatar sheet got background"; else note "avatar sheet title missing"; fi
  fi
else note "avatar popup check failed"; fi
# Dismiss the sheet in place; the drawer stays open underneath.
if ! tap_mode "$OUT/avatar-popup.xml" "text=Cancel|取消"; then adb shell input keyevent KEYCODE_BACK || true; fi
sleep 2

# Settings screen.
dump_ui "$OUT/after_popup.xml"
if ! has_text "$OUT/after_popup.xml" "Settings" && ! has_text "$OUT/after_popup.xml" "设置"; then
  # Recover if the sheet closed the app or the drawer; avoid edge swipes (Android gesture back).
  if ! has_text "$OUT/after_popup.xml" "Homepage" && ! has_text "$OUT/after_popup.xml" "主页"; then
    adb shell am start -W -n ehviewer.pro.max/com.hippo.ehviewer.ui.MainActivity >/dev/null 2>&1 || true
    sleep 6
    dump_ui "$OUT/after_popup.xml"
  fi
  if ! tap_mode "$OUT/after_popup.xml" "rid=search_menu"; then
    adb shell input swipe 60 1200 760 1200 300 || true
  fi
  sleep 2
  dump_ui "$OUT/after_popup.xml"
fi
if tap_mode "$OUT/after_popup.xml" "text=Settings|设置"; then note "settings tapped"; sleep 3; else note "settings tap failed"; fi
capture "settings"
if has_text "$OUT/settings.xml" "Advanced" || has_text "$OUT/settings.xml" "高级" || has_text "$OUT/settings.xml" "About" || has_text "$OUT/settings.xml" "更新与支持"; then note "settings ok"; else note "settings check failed"; fi
if tap_mode "$OUT/settings.xml" "text=EH"; then sleep 2; capture "settings-eh"; fi

# Launcher icon check (probe 1012).
adb shell input keyevent KEYCODE_HOME || true
sleep 2
capture "launcher"

# Splash screen check: slow the animator scale so the entrance frame stays on screen.
OLD_SCALE="$(adb shell settings get global animator_duration_scale 2>/dev/null | tr -dc '0-9.' || true)"
adb shell settings put global animator_duration_scale 10 || true
adb shell am start -n ehviewer.pro.max/com.hippo.ehviewer.ui.splash.SplashActivity >/dev/null 2>&1 || true
sleep 2
capture "splash"
adb shell settings put global animator_duration_scale "${OLD_SCALE:-0}" || true
adb shell input keyevent KEYCODE_HOME || true
sleep 1

# Detail page + top lists (probe 1013).
adb shell am start -n ehviewer.pro.max/com.hippo.ehviewer.ui.MainActivity >/dev/null 2>&1 || true
sleep 7
dump_ui "$OUT/home_detail.xml"
if tap_mode "$OUT/home_detail.xml" "card_title"; then note "detail tapped"; sleep 6; capture "detail"; else note "detail tap failed"; fi
adb shell input keyevent KEYCODE_BACK || true
sleep 2
dump_ui "$OUT/home_after_detail.xml"
if ! tap_mode "$OUT/home_after_detail.xml" "rid=search_menu"; then adb shell input swipe 60 1200 760 1200 300 || true; fi
sleep 2
dump_ui "$OUT/drawer_toplist.xml"
if tap_mode "$OUT/drawer_toplist.xml" "text=Top Lists|排行榜"; then sleep 7; capture "toplist"; else note "toplist tap failed"; fi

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
