#!/bin/bash
# 下载 sing-box libbox AAR（固定版本 + 校验和），放进 app/libs/。
# 来源：singbox-android/libbox GitHub Releases（sing-box 官方 gomobile 绑定打包）
# 许可：GPL-3.0-or-later，个人自用；公开分发 APK 要给对应源码。
set -euo pipefail
cd "$(dirname "$0")/.."
VERSION="1.14.10"
SHA256="31151e3600f6a5844d50cde7b8e5c0b45a45aa0cb4592532898f23f76b0b2326"
mkdir -p app/libs
if [ -f app/libs/libbox.aar ] && echo "$SHA256  app/libs/libbox.aar" | sha256sum -c - >/dev/null 2>&1; then
  echo "libbox.aar 已就绪"
  exit 0
fi
curl -L --retry 3 -o app/libs/libbox.aar \
  "https://github.com/singbox-android/libbox/releases/download/$VERSION/libbox.aar"
echo "$SHA256  app/libs/libbox.aar" | sha256sum -c -
