#!/usr/bin/env bash
# Copies Core WebAssembly 3.0 reference tests (test/core/*.wast and feature subdirectories of
# WebAssembly/spec) at a pinned commit into conformance/core-wasm/spec/, with their license.
# Usage: conformance/core-wasm/update.sh [commit]
set -euo pipefail
commit="${1:-7296ef2a49f97948933a429d754ef3beb4a132ac}"
here="$(cd "$(dirname "$0")" && pwd)"
repo_root="$(cd "$here/../.." && pwd)"
tmp_base="${TMPDIR:-$repo_root/.tmp}"
tmp_base="${tmp_base%/}"
mkdir -p "$tmp_base"
work="$(mktemp -d "$tmp_base/core-wasm.XXXXXX")"
trap 'rm -rf "$work"' EXIT

git -C "$work" init -q
git -C "$work" remote add origin https://github.com/WebAssembly/spec.git
git -C "$work" fetch -q --depth 1 origin "$commit"
git -C "$work" checkout -q FETCH_HEAD

subdirs=(
    bulk-memory
    exceptions
    gc
    memory64
    multi-memory
    relaxed-simd
    simd
)

shopt -s nullglob
staged="$work/spec"
mkdir -p "$staged"
root_files=("$work"/test/core/*.wast)
if [ "${#root_files[@]}" -eq 0 ]; then
    echo "No .wast files found in test/core/ of WebAssembly/spec@$commit" >&2
    exit 1
fi
cp "${root_files[@]}" "$staged/"

summary="core=${#root_files[@]}"
total="${#root_files[@]}"
for dir in "${subdirs[@]}"; do
    src_dir="$work/test/core/$dir"
    if [ ! -d "$src_dir" ]; then
        echo "Expected directory test/core/$dir not found in WebAssembly/spec@$commit" >&2
        exit 1
    fi
    dir_files=("$src_dir"/*.wast)
    if [ "${#dir_files[@]}" -eq 0 ]; then
        echo "No .wast files found in test/core/$dir of WebAssembly/spec@$commit" >&2
        exit 1
    fi
    mkdir -p "$staged/$dir"
    cp "${dir_files[@]}" "$staged/$dir/"
    count="${#dir_files[@]}"
    summary="$summary $dir=$count"
    total=$((total + count))
done

if [ -f "$work/LICENSE" ]; then
    cp "$work/LICENSE" "$staged/"
fi
git -C "$work" rev-parse HEAD > "$staged/COMMIT"

dest="$here/spec"
rm -rf "$dest"
mv "$staged" "$dest"
echo "Copied WebAssembly/spec@$(cat "$dest/COMMIT") ($total .wast files: $summary)"
