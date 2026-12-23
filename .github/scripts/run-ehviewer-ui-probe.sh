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

capture "home"

# Open drawer from the search-bar menu button.
read -r TX TY < <(tap_from_dump "$OUT/home.xml" rid "search_menu") || true
if [ -n "${TX:-}" ]; then
  tap_at "$TX" "$TY"; sleep 2
fi
capture "drawer"

# Tap avatar in the drawer header, then confirm the dialog to open the option sheet.
read -r TX TY < <(tap_from_dump "$OUT/drawer.xml" avatar "avatar") || true
if [ -n "${TX:-}" ]; then tap_at "$TX" "$TY"; else tap_at 131 389; fi
sleep 2
capture "avatar-confirm"
read -r TX TY < <(tap_from_dump "$OUT/avatar-confirm.xml" rid "button1") || true
if [ -n "${TX:-}" ]; then tap_at "$TX" "$TY"; sleep 2; fi
capture "avatar-popup"
adb shell input keyevent KEYCODE_BACK || true
sleep 1

# Open settings from the drawer; if it closed with back, reopen drawer first.
read -r TX TY < <(tap_from_dump "$OUT/drawer.xml" text "设置") || true
if [ -n "${TX:-}" ]; then
  tap_at "$TX" "$TY"; sleep 2
else
  read -r TX TY < <(tap_from_dump "$OUT/home.xml" rid "search_menu") || true
  [ -n "${TX:-}" ] && tap_at "$TX" "$TY" && sleep 2
  read -r TX TY < <(tap_from_dump "$OUT/drawer.xml" text "设置") || true
  [ -n "${TX:-}" ] && tap_at "$TX" "$TY" && sleep 2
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

# Emit compact screenshots + visible text as check-run annotations (max 4096 chars each).
python3 - "$OUT" <<'PY' || true
import base64, io, os, re, sys
out = sys.argv[1]
try:
    from PIL import Image
except Exception as e:
    print("PIL unavailable:", e)
    sys.exit(0)
for name in ["home", "drawer", "avatar-popup", "settings"]:
    png = os.path.join(out, name + ".png")
    if not os.path.exists(png):
        continue
    labels = []
    xmlp = os.path.join(out, name + ".xml")
    if os.path.exists(xmlp):
        s = open(xmlp, encoding="utf-8", errors="ignore").read()
        for m in re.finditer(r'text="([^"]*)"', s):
            v = m.group(1).strip()
            if v and v not in labels:
                labels.append(v)
    im = Image.open(png).convert("RGB")
    w = 120
    im = im.resize((w, max(1, int(im.height * w / im.width))))
    b64 = ""
    for quality in (30, 22, 15, 10, 6):
        buf = io.BytesIO()
        im.save(buf, "JPEG", quality=quality, optimize=True)
        b64 = base64.b64encode(buf.getvalue()).decode()
        if len(b64) <= 3350:
            break
    text = " | ".join(labels[:22])[:360]
    chunks = [b64[i:i+3350] for i in range(0, len(b64), 3350)] or [""]
    for idx, chunk in enumerate(chunks):
        msg = "b64:" + chunk
        if idx == len(chunks) - 1 and text:
            room = 3980 - len(msg) - 6
            if room > 0:
                msg += "\ntext:" + text[:room]
        print(f"::notice title=ui-shot-{name}-{idx+1}of{len(chunks)}::{msg}")
PY

adb logcat -d -t 4000 > "$OUT/logcat.txt" 2>&1 || true
echo "UI probe finished."
