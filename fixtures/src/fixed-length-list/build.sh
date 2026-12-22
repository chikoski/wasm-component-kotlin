#!/usr/bin/env bash
# Builds fixtures/fixed-length-list.wasm from the hand-written WAT. Needs wasm-tools.
set -euo pipefail
cd "$(dirname "$0")"
wasm-tools parse fixed-length-list.wat -o ../../fixed-length-list.wasm
wasm-tools validate --features all ../../fixed-length-list.wasm
wasm-tools component wit ../../fixed-length-list.wasm -o ../../fixed-length-list.wit
