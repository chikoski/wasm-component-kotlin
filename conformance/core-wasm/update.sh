#!/usr/bin/env bash
# Copies Core WebAssembly 2.0 reference tests (test/core/*.wast and test/core/simd/*.wast of
# WebAssembly/spec) plus WebAssembly 3.0 Relaxed SIMD tests (test/core/relaxed-simd/*.wast) at
# pinned commits into conformance/core-wasm/spec/, with their license.
# Usage: conformance/core-wasm/update.sh [wasm2_commit] [relaxed_simd_commit]
set -euo pipefail
commit="${1:-fffc6e12fa454e475455a7b58d3b5dc343980c10}"
relaxed_commit="${2:-7296ef2a49f97948933a429d754ef3beb4a132ac}"
here="$(cd "$(dirname "$0")" && pwd)"
repo_root="$(cd "$here/../.." && pwd)"
tmp_base="${TMPDIR:-$repo_root/.tmp}"
mkdir -p "$tmp_base"
work="$(mktemp -d "$tmp_base/core-wasm.XXXXXX")"
work_relaxed="$(mktemp -d "$tmp_base/core-wasm-relaxed.XXXXXX")"
trap 'rm -rf "$work" "$work_relaxed"' EXIT

git -C "$work" init -q
git -C "$work" remote add origin https://github.com/WebAssembly/spec.git
git -C "$work" fetch -q --depth 1 origin "$commit"
git -C "$work" checkout -q FETCH_HEAD

git -C "$work_relaxed" init -q
git -C "$work_relaxed" remote add origin https://github.com/WebAssembly/spec.git
git -C "$work_relaxed" fetch -q --depth 1 origin "$relaxed_commit"
git -C "$work_relaxed" checkout -q FETCH_HEAD

dest="$here/spec"
rm -rf "$dest"
mkdir -p "$dest/simd" "$dest/relaxed-simd"
cp "$work"/test/core/*.wast "$dest/"
cp "$work"/test/core/simd/*.wast "$dest/simd/"
cp "$work_relaxed"/test/core/relaxed-simd/*.wast "$dest/relaxed-simd/"
if [ -f "$work/LICENSE" ]; then
    cp "$work/LICENSE" "$dest/"
fi
git -C "$work" rev-parse HEAD > "$dest/COMMIT"
git -C "$work_relaxed" rev-parse HEAD > "$dest/COMMIT_RELAXED_SIMD"
core_count="$(ls "$dest"/*.wast | wc -l | tr -d ' ')"
simd_count="$(ls "$dest"/simd/*.wast | wc -l | tr -d ' ')"
relaxed_count="$(ls "$dest"/relaxed-simd/*.wast | wc -l | tr -d ' ')"
echo "Copied WebAssembly/spec@$(cat "$dest/COMMIT") ($core_count core + $simd_count simd) + relaxed-simd@$(cat "$dest/COMMIT_RELAXED_SIMD") ($relaxed_count .wast files)"
