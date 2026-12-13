#!/usr/bin/env bash
# 一键跑两条自测链路（有 res / 无 res），产物留 selftest/out/
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
cd "$ROOT"
echo '### selftest 1/2: 带 vector drawable 的 Hello'
APP_DIR="$HERE/app" OUT_DIR="$HERE/out" APK_NAME=hello.apk ./build.sh --clean --verify
echo '### selftest 2/2: 无 res 的 Hello'
APP_DIR="$HERE/nores/app" OUT_DIR="$HERE/out" APK_NAME=hello-nores.apk ./build.sh --clean
echo '### selftest OK'
