#!/usr/bin/env bash
# Builds the identity helper for arm64 and puts it where Gradle packages it.
set -euo pipefail
cd "$(dirname "$0")"
export CC_aarch64_unknown_linux_musl=aarch64-linux-gnu-gcc
export AR_aarch64_unknown_linux_musl=aarch64-linux-gnu-ar
export CFLAGS_aarch64_unknown_linux_musl="-U_FORTIFY_SOURCE -fno-stack-protector -mno-outline-atomics"
export CARGO_TARGET_AARCH64_UNKNOWN_LINUX_MUSL_LINKER=rust-lld
cargo build --locked --release --target aarch64-unknown-linux-musl
install -D -m 755 target/aarch64-unknown-linux-musl/release/airid ../app/src/main/jniLibs/arm64-v8a/libairid.so
