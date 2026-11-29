#!/bin/bash
# 编译 aicode 的 arm64 单架构 debug 包（可重复使用；JDK 已固化在用户目录，不会被环境回收）。
#
# 用法：./build-arm64.sh
# 产物：app/build/outputs/apk/armsolo/debug/app-armsolo-debug.apk
set -e
cd "$(dirname "$0")"

JAVA_HOME=/home/user/toolchains/jdk-17
ANDROID_HOME=/home/user/android-sdk
export JAVA_HOME ANDROID_HOME ANDROID_SDK_ROOT=$ANDROID_HOME
export PATH=$JAVA_HOME/bin:$PATH

# 机器只有 2 核 4G（cgroup 上限 4G，无 swap）。
# gradle.properties 已设 in-process：Kotlin 编译跑在 Gradle daemon 内，只有一个 JVM。
# 堆太小会 GC 抖动（1.8G 时 CPU 100% 但几乎不推进）；单 flavor 编译峰值约 3G，给 3G 堆。
./gradlew :app:assembleArmsoloDebug \
  -Dorg.gradle.jvmargs="-Xmx3000m -XX:MaxMetaspaceSize=512m -XX:+UseSerialGC" \
  --max-workers=2 --console=plain --offline
