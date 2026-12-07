#!/usr/bin/env bash
set -euo pipefail

APP_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PROFILE=release
DEBUG_FIRMWARE=0
OUT_DIR=""

while [[ "$#" -gt 0 ]]; do
  case "$1" in
    --debug)
      PROFILE=debug
      shift
      ;;
    --release)
      PROFILE=release
      shift
      ;;
    --debug-firmware)
      DEBUG_FIRMWARE=1
      shift
      ;;
    --out-dir)
      [[ "$#" -ge 2 ]] || { echo "Missing value for --out-dir" >&2; exit 2; }
      OUT_DIR="$2"
      shift 2
      ;;
    *)
      echo "Usage: $0 [--release|--debug] [--debug-firmware] [--out-dir DIR]" >&2
      exit 2
      ;;
  esac
done

if [[ -z "$OUT_DIR" ]]; then
  if [[ "$DEBUG_FIRMWARE" -eq 1 ]]; then
    OUT_DIR="$APP_ROOT/androidApp/src/debug/jniLibs"
  else
    OUT_DIR="$APP_ROOT/androidApp/src/release/jniLibs"
  fi
elif [[ "$OUT_DIR" != /* ]]; then
  OUT_DIR="$APP_ROOT/$OUT_DIR"
fi

# Clear legacy shared jniLibs so debug and release builds never collide on duplicate .so files.
rm -rf "$APP_ROOT/androidApp/src/main/jniLibs"

SDK_ROOT="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -z "$SDK_ROOT" && -f "$APP_ROOT/local.properties" ]]; then
  SDK_ROOT="$(sed -n 's/^sdk\.dir=//p' "$APP_ROOT/local.properties" | head -n 1)"
fi
if [[ -z "$SDK_ROOT" ]]; then
  case "$(uname -s)" in
    Darwin) SDK_ROOT="$HOME/Library/Android/sdk" ;;
    Linux) SDK_ROOT="$HOME/Android/Sdk" ;;
  esac
fi
NDK_ROOT="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [[ -z "$NDK_ROOT" && -d "$SDK_ROOT/ndk" ]]; then
  NDK_ROOT="$(find "$SDK_ROOT/ndk" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)"
fi
if [[ ! -d "$NDK_ROOT/toolchains/llvm/prebuilt" ]]; then
  echo "Android NDK missing. Install an NDK with Android Studio or set ANDROID_NDK_HOME." >&2
  exit 1
fi
case "$(uname -s)" in
  Darwin) HOST_TAG=darwin-x86_64 ;;
  Linux) HOST_TAG=linux-x86_64 ;;
  *) echo "Build native Android libraries from macOS or Linux." >&2; exit 1 ;;
esac
TOOLCHAIN="$NDK_ROOT/toolchains/llvm/prebuilt/$HOST_TAG/bin"
if [[ ! -x "$TOOLCHAIN/aarch64-linux-android26-clang" ]]; then
  echo "Android NDK toolchain unavailable at $TOOLCHAIN" >&2
  exit 1
fi
export PATH="$TOOLCHAIN:$PATH"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$TOOLCHAIN/aarch64-linux-android26-clang"
export CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER="$TOOLCHAIN/x86_64-linux-android26-clang"
export CC_aarch64_linux_android="$TOOLCHAIN/aarch64-linux-android26-clang"
export CC_x86_64_linux_android="$TOOLCHAIN/x86_64-linux-android26-clang"
export AR_aarch64_linux_android="$TOOLCHAIN/llvm-ar"
export AR_x86_64_linux_android="$TOOLCHAIN/llvm-ar"

for TARGET in aarch64-linux-android x86_64-linux-android; do
  if ! rustup target list --installed | grep -qx "$TARGET"; then
    rustup target add "$TARGET"
  fi
  CARGO_ARGUMENTS=(build --locked --manifest-path "$APP_ROOT/native/Cargo.toml" --target "$TARGET")
  if [[ "$PROFILE" == release ]]; then
    CARGO_ARGUMENTS+=(--release)
  fi
  if [[ "$DEBUG_FIRMWARE" -eq 1 ]]; then
    CARGO_ARGUMENTS+=(--features debug-firmware)
  fi
  cargo "${CARGO_ARGUMENTS[@]}"
  case "$TARGET" in
    aarch64-linux-android) ABI=arm64-v8a ;;
    x86_64-linux-android) ABI=x86_64 ;;
  esac
  OUTPUT="$OUT_DIR/$ABI"
  mkdir -p "$OUTPUT"
  cp "$APP_ROOT/native/target/$TARGET/$PROFILE/libcranklink_android.so" "$OUTPUT/libcranklink_android.so"
done
