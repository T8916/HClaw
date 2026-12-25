#!/usr/bin/env bash
# 氢Claw 自签名 release APK 构建脚本
# 前提: 首次需按 README「Android 构建」一节准备 .tools/ 工具链
set -e
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TOOLS="$ROOT/.tools"
GRADLE="$TOOLS/gradle-8.7/bin/gradle"

if [ ! -x "$GRADLE" ]; then
  echo "错误: 未找到 Gradle, 请先按 README 准备 .tools/ 工具链" >&2
  exit 1
fi
if [ ! -f "$TOOLS/hclaw-test.jks" ]; then
  echo "错误: 未找到签名证书 .tools/hclaw-test.jks" >&2
  exit 1
fi

# JDK 21 必须 (AGP 8.5 不兼容 JDK 25); 用环境变量传递, 避免中文路径在
# gradle.properties (ISO-8859-1) 里乱码
export JAVA_HOME="$TOOLS/jdk-21.0.2"

cd "$ROOT/android"
"$GRADLE" assembleRelease --no-daemon

APK="app/build/outputs/apk/release/app-release.apk"
if [ -f "$APK" ]; then
  echo ""
  echo "构建完成: $APK"
  java -jar "$TOOLS/sdk/build-tools/35.0.0/lib/apksigner.jar" verify --verbose --print-certs "$APK"
else
  echo "错误: 未找到 APK 产物" >&2
  exit 1
fi
