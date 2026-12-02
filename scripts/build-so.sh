#!/usr/bin/env bash
# 编译 lambda7z 的 native 库并放进 jniLibs。
#
# 用法：./scripts/build-so.sh [arm64-v8a|x86_64 ...]   默认只编 arm64-v8a
#
# 需要：ANDROID_NDK_HOME 指向 NDK（Lamnda 里用的是 28.2.13676358）、
#       rustup target add aarch64-linux-android（x86_64 同理）。
# 不依赖 cargo-ndk：NDK 的 clang 包装 + 环境变量足够，少一个工具链依赖。
set -euo pipefail

cd "$(dirname "$0")/.."

: "${ANDROID_NDK_HOME:?请先 export ANDROID_NDK_HOME=<ndk 目录>}"

# 与 AAR 的 minSdk 保持一致：API 24 的 clang 包装。
API=24
HOST="windows-x86_64"
[ -d "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64" ] && HOST="linux-x86_64"
[ -d "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/darwin-x86_64" ] && HOST="darwin-x86_64"
TOOLCHAIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$HOST/bin"

# 16 KB 页对齐：Play 对新 targetSdk 强制，现在加是零成本，事后补要重发版本。
# 静态链 libc++ 会让它的全局构造进 .init_array，dlopen 时崩——所以这里动态链，
# 并把 libc++_shared.so 一起放进 AAR。
export RUSTFLAGS="${RUSTFLAGS:-} -C link-arg=-Wl,-z,max-page-size=16384"

crates=(arm64-v8a x86_64)
[ "$#" -gt 0 ] && crates=("$@")

for abi in "${crates[@]}"; do
  case "$abi" in
    arm64-v8a)
      triple=aarch64-linux-android
      cc="$TOOLCHAIN/aarch64-linux-android${API}-clang"
      ;;
    x86_64)
      triple=x86_64-linux-android
      cc="$TOOLCHAIN/x86_64-linux-android${API}-clang"
      ;;
    *)
      echo "不认识的 ABI: $abi" >&2
      exit 1
      ;;
  esac

  # Windows 上 NDK 给的是 .cmd 包装，cargo 直接调它。
  [ -f "${cc}.cmd" ] && cc="${cc}.cmd"

  var="$(echo "$triple" | tr '-' '_')"
  export "CC_${var}=$cc"
  export "AR_${var}=$TOOLCHAIN/llvm-ar"
  export "CARGO_TARGET_$(echo "$triple" | tr '[:lower:]-' '[:upper:]_')_LINKER=$cc"

  echo "==> $abi ($triple)"
  cargo build --release --target "$triple" \
    --manifest-path rust/lambda7z-jni/Cargo.toml

  out="lambda7z/src/main/jniLibs/$abi"
  mkdir -p "$out"
  cp "rust/lambda7z-jni/target/$triple/release/liblambda7z.so" "$out/liblambda7z.so"
  echo "   -> $out/liblambda7z.so"
done

# libc++_shared.so：默认**打包**，让 AAR 自包含——否则任何没有自带 C++ runtime
# 的消费方（例如空壳 demo）都会在 dlopen 时报 "cannot locate symbol"。
#   代价：本已自带一份的消费方（DyLike 有 mpv / onnxruntime 带来的那份）会出现
#   重复文件，靠 packaging.jniLibs.pickFirsts 去重，且可能换成 NDK 28.2 的版本。
#   不需要自带时：WITH_LIBCXX=0 ./scripts/build-so.sh
if [ "${WITH_LIBCXX:-1}" = "1" ]; then
  for abi in "${crates[@]}"; do
    case "$abi" in
      arm64-v8a) dir=aarch64-linux-android ;;
      x86_64)    dir=x86_64-linux-android ;;
    esac
    cp "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$HOST/sysroot/usr/lib/$dir/libc++_shared.so" \
       "lambda7z/src/main/jniLibs/$abi/libc++_shared.so"
    # NDK 里那份是未 strip 的（9 MB），AGP 只在出 APK 时才 strip；AAR 里得自己压。
    "$TOOLCHAIN/llvm-strip" --strip-unneeded "lambda7z/src/main/jniLibs/$abi/libc++_shared.so"
  done
fi

echo "完成。"
