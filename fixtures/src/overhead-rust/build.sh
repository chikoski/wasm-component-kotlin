#!/usr/bin/env bash
# Builds fixtures/overhead-rust.wasm (+ overhead.wit) for Android ART AOT overhead measurement (#212). Needs Rust and wasm-tools.
set -euo pipefail
cd "$(dirname "$0")"
rustup target add wasm32-unknown-unknown >/dev/null
cargo build --locked --release --target wasm32-unknown-unknown
wasm-tools component new target/wasm32-unknown-unknown/release/overhead_rust_fixture.wasm -o ../../overhead-rust.wasm
cp overhead.wit ../../overhead.wit
wasm-tools validate ../../overhead-rust.wasm
