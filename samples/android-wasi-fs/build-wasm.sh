#!/usr/bin/env bash
# Builds samples/android-wasi-fs/app/src/main/wasm/wasi-fs-probe.wasm.
# Needs Rust (with wasm32-unknown-unknown) and wasm-tools.
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
GUEST_DIR="$SCRIPT_DIR/guest"
OUT_WASM="$SCRIPT_DIR/app/src/main/wasm/wasi-fs-probe.wasm"

mkdir -p "$(dirname "$OUT_WASM")"
cd "$GUEST_DIR"
rustup target add wasm32-unknown-unknown >/dev/null
cargo build --locked --release --target wasm32-unknown-unknown
wasm-tools component new target/wasm32-unknown-unknown/release/wasi_fs_probe.wasm -o "$OUT_WASM"
wasm-tools validate --features all "$OUT_WASM"
