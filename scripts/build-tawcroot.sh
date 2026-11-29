#!/usr/bin/env bash
# 构建 wmww/tawc 的 tawcroot，并把产物放进本仓的 jniLibs 目录。
#
# 为什么必须走 CI：NDK 只发布 x86_64 宿主的预编译工具链
# （toolchains/llvm/prebuilt/linux-x86_64），本项目容器是 aarch64，
# 本地 `ndk-build` 直接报 Unknown host CPU architecture: aarch64。
# CI 的 ubuntu-latest 是 x86_64，能正常交叉编译。
#
# 产物：静态 ET_EXEC、无 libc，按 Android 的 jniLib 提取规则命名成 lib*.so，
# 放进 app/src/_armJniLibs/arm64-v8a 与 app/src/_x86JniLibs/x86_64。
#
# 许可：wmww/tawc 为 GPL-3.0，与本项目 Aharou 的 GPL-3.0 兼容；
# 分发时保留其 LICENSE，并在 NOTICE 里注明来源与版本。
#
# 用法：
#   scripts/build-tawcroot.sh [--abi=arm64|x86_64|both] [--src=<已 clone 的 tawc 仓库>]
#   --src 省略时 clone 到 $TAWC_CLONE_DIR（默认 build/tawc-src，git 忽略）。
#
# 前置：ANDROID_NDK_HOME，或 $ANDROID_HOME/ndk/<version> 存在其一。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ABI=both
SRC=""
for arg in "$@"; do
    case "$arg" in
        --abi=*) ABI="${arg#--abi=}" ;;
        --src=*) SRC="${arg#--src=}" ;;
        *) echo "未知参数：$arg" >&2; exit 2 ;;
    esac
done

case "$ABI" in
    arm64|x86_64|both) ;;
    *) echo "未知 ABI：$ABI（可选 arm64 / x86_64 / both）" >&2; exit 2 ;;
esac

# 1. NDK
if [ -z "${ANDROID_NDK_HOME:-}" ]; then
    sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/android/sdk}}"
    if [ -d "$sdk/ndk" ]; then
        ANDROID_NDK_HOME="$sdk/ndk/$(ls -1 "$sdk/ndk" | sort -V | tail -1)"
    fi
fi
if [ -z "${ANDROID_NDK_HOME:-}" ] || [ ! -d "${ANDROID_NDK_HOME:-}" ]; then
    echo "找不到 NDK：请设置 ANDROID_NDK_HOME，或把 NDK 装到 \$ANDROID_HOME/ndk/<version>" >&2
    exit 1
fi
export ANDROID_NDK_HOME

# 2. 源码
if [ -z "$SRC" ]; then
    SRC="${TAWC_CLONE_DIR:-$ROOT/build/tawc-src}"
    if [ ! -d "$SRC/tawcroot" ]; then
        echo "==> clone wmww/tawc 到 $SRC"
        mkdir -p "$(dirname "$SRC")"
        git clone --depth 1 https://github.com/wmww/tawc.git "$SRC"
    fi
fi
if [ ! -x "$SRC/tawcroot/build.sh" ] && [ ! -f "$SRC/tawcroot/build.sh" ]; then
    echo "找不到 $SRC/tawcroot/build.sh" >&2
    exit 1
fi

# 3. 构建（tawc 自己的 build.sh 会把产物 stage 到它仓库的 app/src/main/jniLibs）
echo "==> 构建 tawcroot（abi=$ABI）"
bash "$SRC/tawcroot/build.sh" --abi="$ABI"

# 4. 拷进本仓
stage() {
    local from="$SRC/app/src/main/jniLibs/$1/libtawcroot.so"
    local to="$2"
    if [ ! -f "$from" ]; then
        echo "没有产出 $from（tawc 的目录布局可能变了）" >&2
        exit 1
    fi
    mkdir -p "$to"
    cp -f "$from" "$to/libtawcroot.so"
    echo "   $(sha256sum "$to/libtawcroot.so")"
}

case "$ABI" in
    arm64)  stage arm64-v8a "$ROOT/app/src/_armJniLibs/arm64-v8a" ;;
    x86_64) stage x86_64   "$ROOT/app/src/_x86JniLibs/x86_64" ;;
    both)
        stage arm64-v8a "$ROOT/app/src/_armJniLibs/arm64-v8a"
        stage x86_64   "$ROOT/app/src/_x86JniLibs/x86_64"
        ;;
esac

echo "==> 完成。注意：产物是构建生成物，不要提交进仓库。"
