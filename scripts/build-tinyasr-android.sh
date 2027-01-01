#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TINYASR_DIR="$ROOT/third_party/tinyasr"
JNI_SRC="$ROOT/jni/tinyasr_jni.c"
OUT_DIR="$ROOT/jniLibs"
API_LEVEL=26

ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
    ANDROID_NDK_HOME="$(ls -d "$ANDROID_HOME"/ndk/* 2>/dev/null | sort -V | tail -n 1 || true)"
fi
if [[ -z "$ANDROID_NDK_HOME" || ! -d "$ANDROID_NDK_HOME" ]]; then
    echo "Android NDK not found. Install via: sdkmanager \"ndk;28.2.13676358\"" >&2
    exit 1
fi

HOST_TAG="$(uname -s | tr '[:upper:]' '[:lower:]')-$(uname -m)"
TOOLCHAIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$HOST_TAG"
if [[ ! -d "$TOOLCHAIN" ]]; then
    TOOLCHAIN="$(ls -d "$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/* | head -n 1)"
fi

build_abi() {
    local ABI="$1"
    local RUST_TARGET="$2"
    local CLANG_TARGET="$3"
    local EXTRA_RUSTFLAGS="$4"

    echo "=== Building TinyASR JNI for $ABI ($RUST_TARGET) ==="
    local CC_BIN="$TOOLCHAIN/bin/${CLANG_TARGET}${API_LEVEL}-clang"
    local AR_BIN="$TOOLCHAIN/bin/llvm-ar"
    local STRIP_BIN="$TOOLCHAIN/bin/llvm-strip"

    local TARGET_ENV
    TARGET_ENV="$(echo "$RUST_TARGET" | tr '[:lower:]-' '[:upper:]_')"
    (
        cd "$TINYASR_DIR"
        env \
            RUSTFLAGS="$EXTRA_RUSTFLAGS" \
            "CARGO_TARGET_${TARGET_ENV}_LINKER=$CC_BIN" \
            "CARGO_TARGET_${TARGET_ENV}_AR=$AR_BIN" \
            cargo build --release --features c-api --target "$RUST_TARGET"
    )

    mkdir -p "$OUT_DIR/$ABI"
    local LIB_A="$TINYASR_DIR/target/$RUST_TARGET/release/libtinyasr.a"
    local LIB_SO="$OUT_DIR/$ABI/libsparkbox_tinyasr.so"

    "$CC_BIN" -O3 -shared -fPIC \
        -Wl,-z,max-page-size=16384 \
        -I"$TINYASR_DIR/include" \
        "$JNI_SRC" "$LIB_A" \
        -lm -ldl -llog \
        -o "$LIB_SO"

    "$STRIP_BIN" --strip-unneeded "$LIB_SO"
    ls -lh "$LIB_SO"
}

ABIS=("${@:-arm64-v8a armeabi-v7a x86_64}")
if [[ $# -eq 0 ]]; then
    ABIS=(arm64-v8a armeabi-v7a x86_64)
fi

for abi in "${ABIS[@]}"; do
    case "$abi" in
        arm64-v8a)   build_abi arm64-v8a   aarch64-linux-android     aarch64-linux-android "" ;;
        armeabi-v7a) build_abi armeabi-v7a armv7-linux-androideabi   armv7a-linux-androideabi "-C target-feature=+neon" ;;
        x86_64)      build_abi x86_64      x86_64-linux-android      x86_64-linux-android "" ;;
        *) echo "Unknown ABI: $abi" >&2; exit 1 ;;
    esac
done

echo "All requested ABIs built successfully into $OUT_DIR."
