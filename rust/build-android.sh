#!/usr/bin/env bash
# Сборка Rust-ядра (UniFFI cdylib) под Android arm64 и генерация Kotlin-биндингов.
#
# Требуется: rustup target add aarch64-linux-android, Android NDK (28.x),
# Gradle-проект в ../android.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
NDK="${ANDROID_NDK_HOME:-${ANDROID_HOME:-$HOME/Android/Sdk}/ndk/28.2.13676358}"
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
API_LEVEL="${ANDROID_API_LEVEL:-26}"
TARGET="aarch64-linux-android"

if [ ! -x "$TOOLCHAIN/aarch64-linux-android${API_LEVEL}-clang" ]; then
  echo "NDK clang не найден: $TOOLCHAIN/aarch64-linux-android${API_LEVEL}-clang" >&2
  exit 1
fi

export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$TOOLCHAIN/aarch64-linux-android${API_LEVEL}-clang"
export CC_aarch64_linux_android="$TOOLCHAIN/aarch64-linux-android${API_LEVEL}-clang"
export AR_aarch64_linux_android="$TOOLCHAIN/llvm-ar"
# 16 KB page size для Android 15+.
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"

cd "$HERE"
cargo build --release --target "$TARGET" -p ultralight-ffi

SO="$HERE/target/$TARGET/release/libultralight_ffi.so"
JNI_DIR="$ROOT/android/app/src/main/jniLibs/arm64-v8a"
mkdir -p "$JNI_DIR"
cp "$SO" "$JNI_DIR/libultralight_ffi.so"

GEN_DIR="$ROOT/android/app/src/main/java"
rm -rf "$GEN_DIR/uniffi/ultralight_ffi"
# Библиотека для bindgen должна быть нестриженой (в release-профиле strip=true),
# поэтому генерируем биндинги по host-сборке; метаданные UniFFI одинаковы для всех ABI.
cargo build -p ultralight-ffi
cargo run -q -p ultralight-ffi --bin uniffi-bindgen -- generate \
  --library target/debug/libultralight_ffi.so --language kotlin --out-dir "$GEN_DIR" --no-format

echo "OK: $JNI_DIR/libultralight_ffi.so"
echo "Kotlin bindings: $GEN_DIR/uniffi/ultralight_ffi/ultralight_ffi.kt"
