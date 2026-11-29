#!/bin/bash
# 构建环境自检 / 自愈（幂等）。
#
# 目标：环境重置后不必重下重装——所有重资产都放在 /home/user 下，本脚本只补齐缺的部分。
#   /home/user/toolchains/jdk-17    JDK 17（261M）
#   /home/user/android-sdk          Android SDK（609M，platforms/android-36 + build-tools/35.0.0）
#   /home/user/.gradle              Gradle 8.14 发行包 + 依赖缓存（3.1G）
set -e

JDK=/home/user/toolchains/jdk-17
SDK=/home/user/android-sdk
CMDLINE=$SDK/cmdline-tools/latest/bin/sdkmanager

# 1) JDK 17
if [ ! -x "$JDK/bin/java" ]; then
  echo "[setup] JDK 缺失，尝试从系统目录复制…"
  if [ -d /usr/lib/jvm/java-17-openjdk-amd64 ]; then
    mkdir -p /home/user/toolchains
    cp -aL /usr/lib/jvm/java-17-openjdk-amd64 "$JDK" 2>/dev/null || cp -a /usr/lib/jvm/java-17-openjdk-amd64 "$JDK"
  else
    echo "[setup] 系统也无 JDK 17，请先执行："
    echo "        sudo apt-get update && sudo apt-get install -y openjdk-17-jdk-headless"
    exit 1
  fi
fi
echo "[setup] JDK: $("$JDK/bin/java" -version 2>&1 | head -1)"

# 2) Android SDK 组件
if [ ! -x "$CMDLINE" ]; then
  echo "[setup] 缺少 cmdline-tools，无法自动补 SDK 组件；请确认 $SDK 完整。"
  exit 1
fi
need=()
[ -d "$SDK/platforms/android-36" ] || need+=("platforms;android-36")
[ -d "$SDK/build-tools/35.0.0" ] || need+=("build-tools;35.0.0")
[ -d "$SDK/platform-tools" ] || need+=("platform-tools")
if [ ${#need[@]} -gt 0 ]; then
  echo "[setup] 补装 SDK 组件: ${need[*]}"
  yes | "$CMDLINE" "${need[@]}"
fi
echo "[setup] SDK: android-36 / build-tools 35.0.0 / platform-tools 就绪"

# 3) local.properties（被 .gitignore 忽略，环境重置后可能丢失）
REPO="$(cd "$(dirname "$0")" && pwd)"
if [ ! -f "$REPO/local.properties" ] || ! grep -q "^sdk.dir=" "$REPO/local.properties"; then
  echo "sdk.dir=$SDK" > "$REPO/local.properties"
  echo "[setup] 已写入 local.properties"
fi

echo "[setup] 环境就绪，可直接执行 ./build-arm64.sh"
