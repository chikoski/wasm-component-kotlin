#!/usr/bin/env bash
# Builds optimized Rust guest variants for overhead comparison (#233) without touching fixtures/overhead-rust.wasm.
# Verified with rustc 1.100.1 (pinned in rust-toolchain.toml) and wasm-tools 1.258.0.
# Optional post-link size/code pass (unavailable in the initial verification environment):
#   wasm-opt -Os --strip-debug target/wasm32-unknown-unknown/release/overhead_rust_opt_fixture.wasm -o core.opt.wasm
set -euo pipefail
cd "$(dirname "$0")"
rustup target add wasm32-unknown-unknown >/dev/null

CORE_WASM="target/wasm32-unknown-unknown/release/overhead_rust_opt_fixture.wasm"
STACK_FLAG="-C link-arg=-zstack-size=65536"

build_variant() {
  local out_name="$1"
  local features="$2"
  RUSTFLAGS="$STACK_FLAG" cargo build --locked --release --target wasm32-unknown-unknown \
    --no-default-features --features "$features"
  wasm-tools component new "$CORE_WASM" -o "../../$out_name"
  wasm-tools validate "../../$out_name"
}

build_variant "overhead-rust-stack64k.wasm" "std"
build_variant "overhead-rust-talc.wasm" "alloc-talc,no-ctors-guard"
build_variant "overhead-rust-lolalloc.wasm" "alloc-lol,no-ctors-guard"
build_variant "overhead-rust-bump.wasm" "alloc-bump,no-ctors-guard"
