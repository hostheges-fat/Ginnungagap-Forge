#!/usr/bin/env python3
"""Emit compressed probe screenshots as ::notice annotations.

GitHub Actions keeps at most 10 annotations per step, so each screenshot
gets its own step (<= 6 chunks + 1 text notice).
"""
import base64
import io
import os
import re
import sys

OUT = "ui-probe/out"
CHUNK = 3600
MAX_CHUNKS = 6


def main(names):
    try:
        from PIL import Image
    except Exception as e:  # noqa: BLE001
        print("::notice title=ui-error::" + repr(e)[:300])
        return
    for name in names:
        png = os.path.join(OUT, name + ".png")
        if not os.path.exists(png):
            print("::notice title=ui-miss::" + name)
            continue
        labels = []
        xmlp = os.path.join(OUT, name + ".xml")
        if os.path.exists(xmlp):
            raw = open(xmlp, encoding="utf-8", errors="ignore").read()
            for m in re.finditer(r'text="([^"]*)"', raw):
                v = m.group(1).strip()
                if v and v not in labels:
                    labels.append(v)
        try:
            im = Image.open(png).convert("RGB")
            w = 240
            im = im.resize((w, max(1, int(im.height * w / im.width))))
            b64 = ""
            for quality in (42, 32, 24, 16, 10):
                buf = io.BytesIO()
                im.save(buf, "JPEG", quality=quality, optimize=True)
                b64 = base64.b64encode(buf.getvalue()).decode()
                if len(b64) <= MAX_CHUNKS * CHUNK:
                    break
            chunks = [b64[i:i + CHUNK] for i in range(0, len(b64), CHUNK)] or [""]
            for idx, chunk in enumerate(chunks):
                print(f"::notice title=ui-shot-{name}-{idx + 1}of{len(chunks)}::b64:{chunk}")
            text = " | ".join(labels[:24])[:380]
            if text:
                print(f"::notice title=ui-text-{name}::" + text)
        except Exception as e:  # noqa: BLE001
            print("::notice title=ui-error::" + (name + ": " + repr(e))[:300])


if __name__ == "__main__":
    main(sys.argv[1:])
