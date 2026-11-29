#!/usr/bin/env bash
# Builds fixtures/overhead-wat.wasm from the hand-written WAT. Needs wasm-tools.
set -euo pipefail
cd "$(dirname "$0")"
wasm-tools parse overhead-wat.wat -o ../../overhead-wat.wasm
wasm-tools validate ../../overhead-wat.wasm
