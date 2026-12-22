#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
abi=${1:?expected ABI or assets}
out=${2:?expected generated output directory}
if [[ $abi == assets ]]; then
    # 固定与内核一起分发的数据，不让首次 VPN 连接依赖在线下载。
    dir="$out/mihomo"
    mkdir -p "$dir"
    hash=ad4dfb7dea31c94bb637721f43cf0e9adba27cb6ea0910327d16d53d228ce7eb
    url=https://cdn.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@bf58fc37f5e7356cbf35ab8c8c1eb7f243070420/geoip.metadb
    curl -fsSL --proto '=https' --max-time 120 "$url" -o "$dir/geoip.part"
    (cd "$dir" && printf '%s  geoip.part\n' "$hash" | sha256sum -c -)
    mv "$dir/geoip.part" "$dir/geoip.metadb"
    exit 0
fi
case "$abi" in
    arm64-v8a) arch=arm64; triple=aarch64-linux-android ;;
    x86_64) arch=amd64; triple=x86_64-linux-android ;;
    *) echo "Unsupported ABI: $abi" >&2; exit 2 ;;
esac

sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/android/sdk}}
ndk=${ANDROID_NDK_HOME:-$sdk/ndk/27.0.12077973}
llvm="$ndk/toolchains/llvm/prebuilt/linux-x86_64"
[[ -r "$llvm/sysroot/usr/include/jni.h" ]] || { echo 'Android NDK sysroot not found; set ANDROID_NDK_HOME' >&2; exit 1; }
if ! command -v go >/dev/null && [[ -x /opt/go/bin/go ]]; then export PATH="/opt/go/bin:$PATH"; fi
command -v go >/dev/null || { echo 'Go toolchain not found in PATH' >&2; exit 1; }
export GOOS=android GOARCH="$arch" CGO_ENABLED=1 GOWORK=off
if [[ $(uname -m) == x86_64 ]]; then
    export CC="$llvm/bin/${triple}26-clang" CXX="$llvm/bin/${triple}26-clang++" AR="$llvm/bin/llvm-ar"
else
    # 官方 NDK 的主机程序无法在 ARM 容器执行，只复用其目标平台头文件和运行库。
    resource=$(ls -d "$llvm"/lib/clang/* | sort -V | tail -1)
    flags="--target=${triple}26 \"--sysroot=$llvm/sysroot\" \"-resource-dir=$resource\" -fuse-ld=lld -rtlib=compiler-rt -Wno-unused-command-line-argument"
    export CC="clang $flags" CXX="clang++ $flags"
fi
mkdir -p "$out/lib/$abi"
cd "$root/native/mihomo"
# 两种 ABI 可并行构建，不让 Go 补全传递依赖时改写源码或互相覆盖。
cp go.mod "$out/core.mod"
if [[ -f go.sum ]]; then cp go.sum "$out/core.sum"; fi
go build -mod=mod -modfile="$out/core.mod" -buildvcs=false -trimpath -buildmode=c-shared -tags cmfa,with_gvisor \
    -ldflags '-s -w -extldflags=-Wl,-z,max-page-size=16384' \
    -o "$out/lib/$abi/libaharou_mihomo.so" .
