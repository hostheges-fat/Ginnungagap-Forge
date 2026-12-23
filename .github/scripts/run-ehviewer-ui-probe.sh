#!/usr/bin/env bash
set -Eeuo pipefail

# Diagnostic UI probe for Ehviewer Pro Max: installs the exact verified Release
# APK, captures screenshots plus uiautomator dumps, and reports layout issues.
OUT="ui-probe/out"
mkdir -p "$OUT"
APK_PATH="${APK:?APK env is not set}"

echo "Waiting for emulator..."
timeout --foreground --signal=TERM --kill-after=3s 150s adb wait-for-device
adb shell input keyevent KEYCODE_WAKEUP || true
adb shell wm dismiss-keyguard || true
adb shell settings put system accelerometer_rotation 0 || true
adb shell settings put system user_rotation 0 || true
adb shell input keyevent 82 || true

echo "Installing $APK_PATH"
adb install -r "$APK_PATH" > "$OUT/install.log" 2>&1 || { cat "$OUT/install.log"; exit 1; }
adb logcat -c || true

echo "Launching Ehviewer Pro Max"
adb shell am start -W -n ehviewer.pro.max/com.hippo.ehviewer.ui.splash.SplashActivity > "$OUT/launch.log" 2>&1 || true
sleep 7

capture() {
  local name="$1"
  adb exec-out screencap -p > "$OUT/$name.png" 2>/dev/null || true
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || true
  adb pull /sdcard/ui.xml "$OUT/$name.xml" >/dev/null 2>&1 || true
  echo "captured $name"
}

# Advance first-run notices by tapping common confirmation labels when present.
for i in 1 2 3 4; do
  capture "run-0$i"
  python3 - "$OUT/run-0$i.xml" > "$OUT/tap.txt" <<'PY' || true
import re, sys
path=sys.argv[1]
try:
    s=open(path,encoding="utf-8",errors="ignore").read()
except Exception:
    sys.exit(0)
labels=("继续","确定","同意","我知道了","开始使用","进入","跳过","OK","Continue","Agree","Got it","Next","Accept")
for m in re.finditer(r'<node[^>]*>', s):
    tag=m.group(0)
    t=re.search(r'text="([^"]*)"', tag)
    b=re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', tag)
    if not t or not b: continue
    if t.group(1).strip() in labels:
        x1,y1,x2,y2=map(int,b.groups())
        print((x1+x2)//2, (y1+y2)//2)
        break
PY
  if [ -s "$OUT/tap.txt" ]; then
    read -r TX TY < "$OUT/tap.txt"
    adb shell input tap "$TX" "$TY" || true
    sleep 2
  else
    break
  fi
done

# Open the navigation drawer if the home search-bar menu button is present.
python3 - "$OUT/run-0$i.xml" > "$OUT/tap.txt" <<'PY' || true
import re, sys
s=open(sys.argv[1],encoding="utf-8",errors="ignore").read()
for m in re.finditer(r'<node[^>]*>', s):
    tag=m.group(0)
    rid=re.search(r'resource-id="([^"]*search_menu)"', tag)
    b=re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', tag)
    if rid and b:
        x1,y1,x2,y2=map(int,b.groups())
        print((x1+x2)//2, (y1+y2)//2)
        break
PY
if [ -s "$OUT/tap.txt" ]; then
  read -r TX TY < "$OUT/tap.txt"
  adb shell input tap "$TX" "$TY" || true
  sleep 2
  capture "drawer"
  # Try to open Settings from the drawer by its visible label.
  python3 - "$OUT/drawer.xml" > "$OUT/tap.txt" <<'PY' || true
import re, sys
s=open(sys.argv[1],encoding="utf-8",errors="ignore").read()
for m in re.finditer(r'<node[^>]*>', s):
    tag=m.group(0)
    t=re.search(r'text="([^"]*)"', tag)
    b=re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', tag)
    if t and b and t.group(1).strip() in ("设置","Settings"):
        x1,y1,x2,y2=map(int,b.groups())
        print((x1+x2)//2, (y1+y2)//2)
        break
PY
  if [ -s "$OUT/tap.txt" ]; then
    read -r TX TY < "$OUT/tap.txt"
    adb shell input tap "$TX" "$TY" || true
    sleep 2
    capture "settings"
    adb shell input keyevent KEYCODE_BACK || true
    sleep 1
  fi
fi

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
            # Ignore ancestor/descendant containment (normal layout hierarchy).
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
    print(f"### {name}: text_nodes={len(texts)} overlaps={len(overlaps)} clipped={len(clips)} small_touch={len(small)}")
    labels = []
    for n in texts:
        v = (n["text"] or "").strip()
        if v and v not in labels:
            labels.append(v)
    if labels:
        print("- texts: " + " | ".join(labels[:24]))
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
