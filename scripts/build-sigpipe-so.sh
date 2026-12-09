#!/usr/bin/env bash
# 重建 SIGPIPE 的 JNI 库（arm64-v8a / x86_64）。
#
# 为什么不用 AGP 的 externalNativeBuild：官方 NDK 的 prebuilt 只有 linux-x86_64
# 主机工具链，而构建容器是 aarch64，NDK 自带的 clang / CMake 都跑不起来。
# 系统 clang 是 aarch64 版，本身就能交叉编译到 aarch64-linux-android 与 x86_64-linux-android，
# 只要把 sysroot 和 compiler-rt 指到 NDK 里即可（它们与主机架构无关）。
#
# 产物直接落进 jniLibs，随 APK 打包；SigpipeGuard 加载失败会退化成空操作。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
NDK="${ANDROID_NDK_HOME:-/root/android/sdk/ndk/27.0.12077973}"
LLVM="$NDK/toolchains/llvm/prebuilt/linux-x86_64"
SYSROOT="$LLVM/sysroot"
# NDK r27 的 clang 运行时在 lib/clang/18 下；换 NDK 版本时要同步改这里。
RESDIR="$LLVM/lib/clang/18"
SRC="$ROOT/app/src/main/cpp/sigpipe.cpp"

if [ ! -f "$SYSROOT/usr/include/jni.h" ]; then
  echo "找不到 NDK sysroot：$SYSROOT" >&2
  exit 1
fi

build() {
  local target="$1"
  local out="$2"
  clang++ --target="$target" \
    --sysroot="$SYSROOT" \
    -resource-dir="$RESDIR" \
    -rtlib=compiler-rt \
    -fPIC -shared -O2 -nostdlib++ \
    -o "$out" "$SRC"
  echo "built $out"
}

build aarch64-linux-android26 "$ROOT/app/src/_armJniLibs/arm64-v8a/libaharou-sigpipe.so"
build x86_64-linux-android26 "$ROOT/app/src/_x86JniLibs/x86_64/libaharou-sigpipe.so"
